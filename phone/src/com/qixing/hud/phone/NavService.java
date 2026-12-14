package com.qixing.hud.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.util.Log;

import com.qixing.hud.common.Geo;
import com.qixing.hud.common.Edition;
import com.qixing.hud.common.L;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns GPS, the navigation engine, voice prompts and the link to the glasses. */
public class NavService extends Service {
    private static final String TAG = "QixingNav";
    private static final String CH = "nav";
    static volatile NavService I;

    private HandlerThread th;
    private Handler h;
    private LocationManager lm;
    private volatile TextToSpeech tts;
    private volatile boolean ttsReady;
    private PowerManager.WakeLock cpuLock;
    final GlassesLink link = new GlassesLink();
    private final ExecutorService net = Executors.newSingleThreadExecutor();

    // State read by the UI (written on the nav thread).
    volatile Location last;
    private volatile long lastGpsFixNs;
    volatile Route route;
    volatile boolean navigating, simulating, arrived, rerouting;
    volatile String uiAction = "", uiRoad = "", uiMsg = "", uiMan = "";
    /** The turn right after the next one, when it follows within Prompts.THEN_GAP; else "". */
    volatile String uiThen = "";
    volatile int uiExit;
    volatile double uiMdist, uiRem;
    volatile long uiEta;
    volatile boolean voiceOn = true;

    // Engine state (nav thread only).
    private final Tracker tracker = new Tracker();
    private int offCount;
    static final double AWAY_OFF = 20;
    static final int AWAY_FIXES = 2;
    private int awayCount; // fixes in a row moving away from the route
    private long lastRerouteAt;
    private long arrivedAt;
    private final Prompts prompts = new Prompts();
    private double simAlong;
    volatile double simSpeed = 5.0; // m/s; the adb test hook may raise it
    private int simTicks;
    volatile boolean simDetour;
    private long lastStateAt;
    private final double[] tmp = new double[3];
    private double speedAvg;
    private boolean offAnnounced, rerouteFailSpoken;
    private long msgUntil;
    // The glasses link during a ride: when it drops, say so on the phone (the prompts move to the
    // phone's speaker by themselves) and say again when it is back. A few seconds' grace, so a
    // switch between Bluetooth and Wi-Fi is not announced.
    private boolean glassesSeen, glassesLostSpoken;
    private long glassesLostAt;
    static final long GLASSES_LOST_MS = 5000;
    private int crossingTries;
    /** After this many failed tries the rider is told the crossing warnings are missing. */
    static final int CROSSING_WARN_TRY = 3;
    /** Then one try a minute, for about an hour. */
    static final int CROSSING_MAX_TRIES = 60;
    private String notifTitle;
    private long notifAt;

    // Settings (written from the UI).
    volatile boolean voiceOnGlasses = true; // play prompts on the glasses' speaker when connected
    volatile boolean ecoScreen;             // glasses screen only lights up near turns
    private android.media.AudioManager audio;
    private android.media.AudioFocusRequest focusReq;
    private int clipSeq;

    private final LocationListener gpsListener = new LocationListener() {
        @Override public void onLocationChanged(Location loc) { onLocation(loc, SRC_GPS); }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };
    private final LocationListener netListener = new LocationListener() {
        @Override public void onLocationChanged(Location loc) { onLocation(loc, SRC_NET); }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };

    /** Android's fused location (GPS + Wi-Fi + motion sensors), where the phone has it. */
    private final LocationListener fusedListener = new LocationListener() {
        @Override public void onLocationChanged(Location loc) { onLocation(loc, SRC_FUSED); }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };
    static final int SRC_GPS = 0, SRC_NET = 1, SRC_FUSED = 2;
    private volatile long lastGpsSeenNs, lastFusedNs;
    private volatile double lastGpsAcc = 99, lastFusedAcc = 99;

    // Running: steps keep the position moving when GPS wanders or drops out for a moment.
    private final StepPace steps = new StepPace();
    private android.hardware.SensorManager sensors;
    private boolean stepsOn;
    private final android.hardware.SensorEventListener stepListener = new android.hardware.SensorEventListener() {
        @Override public void onSensorChanged(android.hardware.SensorEvent e) { steps.onStep(e.timestamp); }
        @Override public void onAccuracyChanged(android.hardware.Sensor sensor, int accuracy) {}
    };
    /** Metres carried forward on steps since the last fix (bounded: steps cannot steer). */
    private double coasted;
    static final double MAX_COAST = 80;

    // Weak position: said once, so the runner or rider knows to check the street signs.
    private long weakSince;
    private long goodSince;
    private boolean weakSpoken;
    static final long WEAK_MS = 6000;
    static final double WEAK_ACC = 20;

    /** The "navigation started" sentence, until it is said (nav thread). */
    private String startSay;

    /** Router.RIDE or Router.RUN: picked on the phone or on the glasses; remembered. */
    volatile String sport = Router.RIDE;

    @Override
    public void onCreate() {
        super.onCreate();
        I = this;
        android.content.SharedPreferences prefs = getSharedPreferences("p", MODE_PRIVATE);
        L.apply(prefs.getString("lang", Edition.lang(this)));
        voiceOn = prefs.getBoolean("voice", true);
        voiceOnGlasses = prefs.getBoolean("voiceGlasses", true);
        ecoScreen = prefs.getBoolean("eco", false);
        sport = Router.RUN.equals(prefs.getString("sport", Router.RIDE)) ? Router.RUN : Router.RIDE;
        link.onSport = this::setSportFromGlasses;
        audio = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        focusReq = new android.media.AudioFocusRequest.Builder(
                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(navAttrs())
                .build();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, L.t("骑行/跑步", "Bike/Run"), NotificationManager.IMPORTANCE_LOW));
        Notification n = notif(idleTitle(), idleText());
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(1, n);
        }
        th = new HandlerThread("nav");
        th.start();
        h = new Handler(th.getLooper());
        link.start();
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        startGps();
        ttsRestartAt = SystemClock.elapsedRealtime();
        initTts();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qixing:nav");
        h.post(heartbeat);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // A background restart could not regain location access anyway; the user reopens the app.
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        I = null;
        try {
            lm.removeUpdates(gpsListener);
            lm.removeUpdates(netListener);
            lm.removeUpdates(fusedListener);
        } catch (Exception ignored) {
        }
        link.stop();
        if (tts != null) tts.shutdown();
        if (cpuLock.isHeld()) cpuLock.release();
        th.quitSafely();
        net.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notif(String title, String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotif(String title, String text) {
        getSystemService(NotificationManager.class).notify(1, notif(title, text));
    }

    void startGps() {
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, gpsListener, th.getLooper());
        } catch (Exception e) {
            Log.w(TAG, "gps: " + e);
        }
        try {
            // Android 12+: the system's fused position. Near tall buildings and under trees it is
            // usually steadier than GPS alone; either one is used, whichever is better right now.
            if (Build.VERSION.SDK_INT >= 31 && lm.getAllProviders().contains(LocationManager.FUSED_PROVIDER)) {
                // High accuracy explicitly: the plain request would be "balanced" (power-saving).
                android.location.LocationRequest req = new android.location.LocationRequest.Builder(1000)
                        .setQuality(android.location.LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateIntervalMillis(1000)
                        .build();
                lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, req, r -> h.post(r), fusedListener);
            }
        } catch (Exception e) {
            Log.w(TAG, "fused location: " + e);
        }
        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000, 0, netListener, th.getLooper());
            }
        } catch (Exception e) {
            Log.w(TAG, "network location: " + e);
        }
        Location seed = cachedStartFix();
        if (seed != null) h.post(() -> {
            // A provider callback may already have delivered a live fix during startup.
            if (last == null) last = seed;
        });
    }

    private Location cachedStartFix() {
        Location gps = lastKnown(LocationManager.GPS_PROVIDER);
        if (usableStartFix(gps)) return gps;
        Location network = lastKnown(LocationManager.NETWORK_PROVIDER);
        if (gps == null || usableStartFix(network)) return network;
        // Simulations can still start from an old fix. Use whichever was recorded last.
        if (network != null && network.getElapsedRealtimeNanos() > gps.getElapsedRealtimeNanos())
            return network;
        return gps;
    }

    private Location lastKnown(String provider) {
        try {
            Location fix = lm.getLastKnownLocation(provider);
            if (fix == null) return null;
            long time = fix.getElapsedRealtimeNanos();
            return time > 0 && time <= SystemClock.elapsedRealtimeNanos() ? fix : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    boolean gpsGood() {
        return FixTiming.recent(lastGpsFixNs, SystemClock.elapsedRealtimeNanos(), FixTiming.GPS_GOOD_MAX_MS);
    }

    void setVoice(boolean on) {
        Log.i(TAG, "voice prompts " + (on ? "on" : "off"));
        voiceOn = on;
        getSharedPreferences("p", MODE_PRIVATE).edit().putBoolean("voice", on).apply();
    }

    // ---------------------------------------------------------------- navigation control

    void startNav(Route r, boolean sim) {
        // An engine idle for a long time may have been cut off: start the run with a fresh one.
        if (SystemClock.elapsedRealtime() - Math.max(ttsLastOk, ttsRestartAt) > TTS_IDLE_MS) restartTts("idle before a run", null);
        h.post(() -> {
            h.removeCallbacks(simTick);
            route = r;
            navigating = true;
            simulating = sim;
            arrived = false;
            rerouting = false;
            tracker.reset();
            tracker.minMove = r.run() ? 1.6 : 2;
            offCount = 0;
            awayCount = 0;
            rejected = 0;
            glassesSeen = !link.clients.isEmpty();
            weakSince = 0;
            weakSpoken = false;
            coasted = 0;
            setSteps(r.run() && !sim);
            glassesLostSpoken = false;
            glassesLostAt = 0;
            crossingTries = 0;
            loadCrossings(r);
            speedAvg = 0;
            lastRerouteAt = 0;
            offAnnounced = false;
            rerouteFailSpoken = false;
            msgUntil = 0;
            notifTitle = null;
            prompts.clear();
            uiAction = "";
            uiMan = "";
            uiThen = "";
            uiExit = 0;
            uiRoad = "";
            uiMdist = 0;
            uiRem = r.totalDist;
            uiEta = System.currentTimeMillis() + (long) (r.totalDur * 1000);
            uiMsg = "";
            sendRoute(r);
            if (!sim) saveResume(r);
            if (!cpuLock.isHeld()) cpuLock.acquire(6 * 60 * 60 * 1000L);
            long mins = Math.max(1, Math.round(r.totalDur / 60));
            String sport = r.run() ? "跑步" : "";
            String startEn = sim ? "Simulated " + (r.run() ? "running " : "") + "navigation started. "
                    : r.run() ? "Running navigation started. " : "Navigation started. ";
            // Said with the first turn prompt when one is due at once: a separate prompt right
            // after would cut this one off. Said on its own if no fix comes within 2.5 s.
            startSay = (L.en
                    ? startEn + sayDist(r.totalDist)
                    + ", about " + mins + (mins == 1 ? " minute." : " minutes.") + Router.spokenWarning(r)
                    : "开始" + (sim ? "模拟" : "") + sport + "导航，全程" + Geo.fmtDist(r.totalDist) + "，大约" + mins + "分钟"
                    + Router.spokenWarning(r));
            h.postDelayed(() -> {
                if (startSay != null && navigating && route == r) {
                    speak(startSay);
                    startSay = null;
                }
            }, 2500);
            updateNotif(L.t("导航中：", "Navigating: ") + r.destName, L.t("全程 ", "Total ") + Geo.fmtDist(r.totalDist));
            if (sim) {
                simAlong = 0;
                simTicks = 0;
                h.post(simTick);
            } else if (last != null) {
                // Initialize the new route from the current fix without treating it as a new fix.
                processNav(last, false);
            }
        });
    }

    void stopNav() {
        h.post(() -> {
            boolean was = navigating;
            stopNavNow();
            if (was) speak(L.t("导航已结束", "Navigation ended."));
        });
    }

    private final Runnable simTick = new Runnable() {
        @Override
        public void run() {
            Route r = route;
            if (!simulating || r == null) return;
            simAlong += simSpeed;
            r.pointAt(simAlong, tmp);
            Location l = new Location("sim");
            l.setLatitude(tmp[0]);
            l.setLongitude(tmp[1]);
            l.setBearing((float) tmp[2]);
            l.setSpeed((float) simSpeed);
            l.setAccuracy(4f);
            l.setTime(System.currentTimeMillis());
            l.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
            simTicks++;
            if (simDetour && simAlong > 600 && simAlong <= 600 + simSpeed * 15) {
                // Test hook: ride 120 m to the right of the route for 15 s to exercise rerouting.
                double b = Math.toRadians(tmp[2] + 90);
                l.setLatitude(tmp[0] + 120 * Math.cos(b) / 111320.0);
                l.setLongitude(tmp[1] + 120 * Math.sin(b) / (111320.0 * Math.cos(Math.toRadians(tmp[0]))));
            }
            processNav(l, true);
            if (!simulating) return;
            // Keep ticking at the end point so the arrival screen times out like a real ride.
            if (simAlong > r.totalDist) simAlong = r.totalDist;
            h.postDelayed(this, 1000);
        }
    };

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            // An exception on this thread would close the app mid-ride: never let one out.
            try {
                beat();
            } catch (Throwable t) {
                Log.w(TAG, "heartbeat: " + t);
            }
            h.postDelayed(this, 1000);
        }

        private void beat() {
            watchGlasses();
            if (SystemClock.elapsedRealtime() - lastStateAt > 1500) {
                // No fresh fix: refresh the glasses (GPS-weak flag, clock) without re-judging position.
                // Running, the steps carry the position on along the route meanwhile.
                boolean coast = false;
                if (navigating && route != null && route.run() && stepsOn && !simulating && !arrived) {
                    double v = steps.speed(SystemClock.elapsedRealtimeNanos());
                    // Only if the last fix showed real movement (not jogging on the spot).
                    Location lf = last;
                    boolean wasMoving = lf != null && lf.hasSpeed() && lf.getSpeed() > 0.8;
                    if (v > 0 && wasMoving && coasted < MAX_COAST) {
                        double d = Math.min(v * 1.0, MAX_COAST - coasted);
                        coasted += d;
                        tracker.coast(route, d, SystemClock.elapsedRealtimeNanos());
                        coast = true;
                    }
                }
                if (navigating && route != null && last != null && !simulating) {
                    if (!gpsGood() && !fusedPreferred()) watchAccuracy(99);
                    processNav(last, false, coast);
                }
                else if (!navigating) sendIdle();
                // Nothing to report (e.g. no fix yet): still keep the link alive, or the glasses'
                // 9-second watchdog would drop and redial it over and over.
                if (SystemClock.elapsedRealtime() - lastStateAt > 2500) link.sendOnce("{\"type\":\"ping\"}");
            }
        }
    };

    // ---------------------------------------------------------------- engine

    private int rejected; // consecutive fixes thrown away (nav thread)

    /** How old a fix is, in seconds. */
    static double ageSec(Location l) {
        return (SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1e9;
    }

    /** A position recent and precise enough to start a route from. */
    boolean hasFreshFix() {
        return usableStartFix(last);
    }

    private static boolean usableStartFix(Location l) {
        return l != null && (!l.hasAccuracy() || l.getAccuracy() <= 100)
                && FixTiming.recent(l.getElapsedRealtimeNanos(), SystemClock.elapsedRealtimeNanos(),
                        FixTiming.START_MAX_MS);
    }

    /** The fused position is used while it is fresh and at least about as precise as GPS. */
    private boolean fusedPreferred() {
        long now = SystemClock.elapsedRealtimeNanos();
        boolean fused = now - lastFusedNs < 2_500_000_000L;
        boolean gpsFresh = now - lastGpsSeenNs < 2_500_000_000L;
        return fused && (!gpsFresh || lastFusedAcc <= lastGpsAcc + 3);
    }

    private void onLocation(Location loc, int src) {
        long fixNs = loc.getElapsedRealtimeNanos();
        if (!FixTiming.recent(fixNs, SystemClock.elapsedRealtimeNanos(), FixTiming.LIVE_MAX_MS)) return;
        double fixAcc = loc.hasAccuracy() ? loc.getAccuracy() : 50;
        if (src == SRC_GPS) {
            lastGpsSeenNs = fixNs;
            lastGpsAcc = fixAcc;
            if (fusedPreferred()) return;
        } else if (src == SRC_FUSED) {
            lastFusedNs = fixNs;
            lastFusedAcc = fixAcc;
            if (!fusedPreferred()) return;
        }
        boolean gps = src != SRC_NET;
        Location previous = last;
        if (previous != null && fixNs <= previous.getElapsedRealtimeNanos()) {
            // Providers can deliver an older cached fix after a newer one. It must not move the
            // rider backwards or count twice toward an off-route decision.
            return;
        }
        if (!gps && (gpsGood() || fusedPreferred())) return; // GPS is better whenever we have it
        if (navigating && !simulating) {
            // While riding, a bad fix is worse than no fix: it would move the rider on the map,
            // and could even look like an arrival. Skip very imprecise fixes and impossible jumps
            // (but never more than a few in a row, so a real jump is accepted in the end).
            Location p = prevFix;
            boolean vague = loc.hasAccuracy() && loc.getAccuracy() > 80;
            boolean jump = false;
            if (p != null) {
                double dt = (loc.getElapsedRealtimeNanos() - p.getElapsedRealtimeNanos()) / 1e9;
                jump = dt > 0 && dt < 5 && p.distanceTo(loc) / dt > 35; // over 125 km/h on a bike
            }
            if ((vague || jump) && rejected < 5) {
                rejected++;
                Log.i(TAG, "fix skipped: " + (vague ? "accuracy " + Math.round(loc.getAccuracy()) + " m" : "jump"));
                return;
            }
        }
        rejected = 0;
        if (src == SRC_GPS || (src == SRC_FUSED && fixAcc <= WEAK_ACC)) lastGpsFixNs = fixNs;
        coasted = 0;
        loc = withMotion(loc);
        last = loc;
        if (simulating) return;
        if (navigating && route != null) processNav(loc, true);
        else sendIdle();
    }

    private Location prevFix;

    /**
     * Fills in speed and heading from the previous fix when the provider gives none (network fixes,
     * some GPS chips). Movement smaller than the GPS noise counts as standing still.
     */
    private Location withMotion(Location loc) {
        Location p = prevFix;
        prevFix = loc;
        if (p == null || (loc.hasSpeed() && loc.hasBearing())) return loc;
        double dt = (loc.getElapsedRealtimeNanos() - p.getElapsedRealtimeNanos()) / 1e9;
        if (dt < 0.5 || dt > 10) return loc;
        Location l = new Location(loc);
        double d = p.distanceTo(loc);
        double noise = Math.max(3, (loc.hasAccuracy() ? loc.getAccuracy() : 10) * 0.5);
        boolean moving = d > noise;
        if (!loc.hasSpeed()) l.setSpeed(moving ? (float) Math.min(d / dt, 30) : 0f);
        if (!loc.hasBearing() && moving) l.setBearing(p.bearingTo(loc));
        return l;
    }

    private void processNav(Location loc, boolean fresh) {
        processNav(loc, fresh, false);
    }

    /** coast: no new fix, but the position was carried forward on steps (prompts still count). */
    private void processNav(Location loc, boolean fresh, boolean coast) {
        // Runs on the location thread: an exception here would close the app mid-ride.
        try {
            processNavInner(loc, fresh, coast);
        } catch (Throwable t) {
            Log.w(TAG, "nav: " + t);
        }
    }

    private void processNavInner(Location loc, boolean fresh, boolean coast) {
        Route r = route;
        if (r == null) return;
        double la = loc.getLatitude(), lo = loc.getLongitude();
        double acc = loc.hasAccuracy() ? loc.getAccuracy() : 30;
        double spd = loc.hasSpeed() ? loc.getSpeed() : 0;
        if (!fresh) spd = 0; // stale fix: we do not know that we are moving
        else speedAvg = speedAvg * 0.9 + spd * 0.1;

        long nowNs = SystemClock.elapsedRealtimeNanos();
        if (fresh && r.run() && stepsOn) {
            steps.calibrate(spd, acc, nowNs);
            tracker.acc = acc;
            tracker.stepSpd = steps.speed(nowNs);
        } else {
            tracker.stepSpd = 0;
        }
        if (fresh && !simulating) watchAccuracy(acc);
        Route.Match m = tracker.update(r, la, lo, spd,
                loc.hasBearing() ? loc.getBearing() : Double.NaN,
                fresh ? loc.getElapsedRealtimeNanos() : 0);
        double along = tracker.along;
        double rem = Math.max(0, r.totalDist - along);

        // Off-route -> reroute.
        if (fresh && (!simulating || simDetour) && !arrived) {
            // Running routes often follow a pavement a few metres beside the mapped road, and a
            // runner cuts across squares: a little more room before calling it off route.
            boolean run = r.run();
            double limit = Math.max(run ? 40 : 35, acc * 1.3);
            if (m.off > limit && acc < 60) {
                offCount++;
            } else if (m.off <= limit) {
                offCount = 0;
                offAnnounced = false; // back on the route: a later detour may be announced again
            }
            // A wrong turn (missed the turn, or turned one street early) shows up sooner as riding
            // away from the route than as 3 fixes beyond the limit.
            boolean away = acc < 60 && tracker.movingAway(r, m, la, lo, spd,
                    loc.hasBearing() ? loc.getBearing() : Double.NaN, Math.max(run ? 25 : AWAY_OFF, acc));
            awayCount = away ? awayCount + 1 : 0;
            if ((offCount >= (run ? 4 : 3) || awayCount >= (run ? 3 : AWAY_FIXES)) && !rerouting
                    && (lastRerouteAt == 0 || SystemClock.elapsedRealtime() - lastRerouteAt > 12000)) {
                reroute(la, lo);
            }
        }

        if (fresh && !arrived && r.hasArrived(along, m.off, la, lo)) {
            arrived = true;
            arrivedAt = SystemClock.elapsedRealtime();
            speak(L.t("已到达目的地附近，本次导航结束", "You have arrived. Navigation ended."));
            uiMsg = L.t("已到达", "Arrived");
        }
        if (arrived && SystemClock.elapsedRealtime() - arrivedAt > 25000) {
            stopNavNow();
            return;
        }

        // Next real maneuver.
        Route.Step next = null;
        int nextIdx = -1;
        for (int i = 1; i < r.steps.size(); i++) {
            Route.Step s = r.steps.get(i);
            if (s.along > along + 3 && (!s.silent || "arrive".equals(s.type))) {
                next = s;
                nextIdx = i;
                break;
            }
        }
        double mdist = next == null ? rem : next.along - along;
        String act, road, code;
        int exit = 0;
        double mlat = r.destLat, mlon = r.destLon;
        if (next == null) {
            act = L.t("到达目的地", "Arrive");
            road = r.destName;
            code = "arrive";
        } else {
            act = Instr.action(next);
            road = Instr.road(next);
            code = next.code;
            exit = next.exit;
            mlat = next.lat;
            mlon = next.lon;
            if ("arrive".equals(next.type)) road = r.destName;
        }
        // The turn after the next one, and how far after it: shown as "随后 ↱" on the glasses and
        // the phone when it follows closely, and used to lay the turn arrow over both turns.
        // A roundabout's own "exit roundabout" step is part of it, not a turn of its own: its
        // distance is sent as rlen (the arrow and the ring end there) and it is skipped here.
        String man2 = "", act2 = "";
        int exit2 = 0;
        double gap = -1, rlen = -1;
        if (next != null) {
            for (int i = nextIdx + 1; i < r.steps.size(); i++) {
                Route.Step s = r.steps.get(i);
                if (s.silent && !"arrive".equals(s.type)) continue;
                if (Instr.isRoundaboutExit(next, s)) {
                    rlen = Math.max(0, s.along - next.along);
                    continue;
                }
                man2 = s.code;
                act2 = Instr.action(s);
                exit2 = s.exit;
                gap = Math.max(0, s.along - next.along);
                break;
            }
        }
        if (arrived) {
            act = L.t("已到达", "Arrived");
            road = r.destName;
            code = "arrive";
            mdist = 0;
        }

        // Voice prompts (see Prompts).
        if ((fresh || coast) && next != null && !arrived) {
            String text = prompts.next(r, nextIdx, mdist, spd, ageSec(loc));
            if (startSay != null) {
                text = text == null ? startSay : startSay + L.t("。", " ") + text;
                startSay = null;
            }
            if (text != null) speak(text);
        }

        // ETA: blend measured speed with the router's estimate.
        double remDur = r.totalDist > 0 ? r.totalDur * rem / r.totalDist : 0;
        if (speedAvg > (r.run() ? 1.5 : 2.0)) remDur = rem / speedAvg;
        long eta = System.currentTimeMillis() + (long) (remDur * 1000);

        double brg = tracker.brg;

        uiAction = act;
        uiThen = !arrived && gap >= 0 && gap < Prompts.THEN_GAP ? act2 : "";
        uiMan = code;
        uiExit = exit;
        uiRoad = road;
        uiMdist = mdist;
        uiRem = rem;
        uiEta = eta;
        if (!rerouting && !arrived && SystemClock.elapsedRealtime() > msgUntil) uiMsg = "";
        if (fresh) updateNavNotif(r, mdist, act, road, rem);

        try {
            JSONObject j = new JSONObject();
            j.put("type", "state");
            j.put("nav", true);
            j.put("sim", simulating);
            j.put("gps", simulating || gpsGood());
            j.put("lat", tracker.lat);
            j.put("lon", tracker.lon);
            j.put("acc", Math.round(acc));
            j.put("spd", round1(spd));
            j.put("brg", Math.round(brg));
            j.put("rid", r.id);
            j.put("seg", m.seg);
            j.put("along", Math.round(along));
            j.put("man", code);
            j.put("exit", exit);
            j.put("act", act);
            j.put("road", road);
            j.put("mdist", Math.round(mdist));
            j.put("mlat", mlat);
            j.put("mlon", mlon);
            if (gap >= 0 && !arrived) {
                j.put("man2", man2);
                j.put("act2", act2);
                j.put("exit2", exit2);
                j.put("gap", Math.round(gap));
            }
            if (rlen >= 0 && !arrived) j.put("rlen", Math.round(rlen));
            j.put("rem", Math.round(rem));
            j.put("eta", eta);
            j.put("sport", r.sport);
            if (r.run()) {
                // The next road crossing, for the warning on the glasses.
                double[] x = arrived ? null : Crossings.nextAfter(r.crossings, along - 3);
                if (x != null && x[0] - along <= 150) {
                    j.put("xd", Math.round(x[0] - along));
                    j.put("xk", (int) x[1]);
                }
            }
            j.put("dest", r.destName);
            j.put("msg", uiMsg);
            j.put("arr", arrived);
            j.put("eco", ecoScreen);
            j.put("lang", L.en ? "en" : "zh");
            link.sendState(j.toString());
            lastStateAt = SystemClock.elapsedRealtime();
        } catch (Exception e) {
            Log.w(TAG, "state: " + e);
        }
    }

    /** Next turn on the phone's notification / lock screen; throttled so it does not flicker. */
    private void updateNavNotif(Route r, double mdist, String act, String road, double rem) {
        String title = (arrived ? L.t("已到达", "Arrived") : Geo.fmtDist(Math.round(mdist / 10.0) * 10) + "  " + act);
        String text = (road.isEmpty() ? "" : road + " · ") + L.t("剩余 ", "Remaining ") + Geo.fmtDist(rem);
        long now = SystemClock.elapsedRealtime();
        if (title.equals(notifTitle) || now - notifAt < 3000) return;
        notifTitle = title;
        notifAt = now;
        try {
            updateNotif(title, text);
        } catch (Exception ignored) {
        }
    }

    private void stopNavNow() {
        setSteps(false);
        startSay = null;
        // A preview may run while an unfinished real ride is saved for later.
        if (navigating && !simulating) clearResume();
        navigating = false;
        simulating = false;
        route = null;
        arrived = false;
        rerouting = false;
        h.removeCallbacks(simTick);
        if (cpuLock.isHeld()) cpuLock.release();
        link.sendRoute("{\"type\":\"route\",\"rid\":-1,\"pts\":[]}");
        sendIdle();
        updateNotif(idleTitle(), idleText());
    }

    /** Step detector on while running (needs the "physical activity" permission). */
    private void setSteps(boolean on) {
        try {
            if (sensors == null) sensors = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
            if (on == stepsOn) return;
            if (!on) {
                sensors.unregisterListener(stepListener);
                stepsOn = false;
                return;
            }
            if (Build.VERSION.SDK_INT >= 29 && checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.i(TAG, "steps: no permission");
                return;
            }
            android.hardware.Sensor sd = sensors.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_DETECTOR);
            if (sd == null) return;
            steps.reset();
            stepsOn = sensors.registerListener(stepListener, sd, android.hardware.SensorManager.SENSOR_DELAY_FASTEST, h);
        } catch (Exception e) {
            Log.w(TAG, "steps: " + e);
        }
    }

    /**
     * Tells the rider once when the position has been vague for a few seconds (tall buildings,
     * trees, a tunnel): the turn distances may be off, so check the street signs. acc 99: no fix.
     */
    private void watchAccuracy(double acc) {
        long now = SystemClock.elapsedRealtime();
        if (acc > WEAK_ACC) {
            goodSince = 0;
            if (weakSince == 0) weakSince = now;
            if (!weakSpoken && now - weakSince >= WEAK_MS && !arrived) {
                weakSpoken = true;
                speak(L.t("定位信号弱，距离可能不准，请留意路口和路牌", "Weak GPS signal. Distances may be off; watch for the street signs."));
                uiMsg = L.t("定位信号弱 · 请看路牌", "Weak GPS · check street signs");
                msgUntil = now + 10000;
            }
        } else if (acc <= 12) {
            weakSince = 0;
            if (goodSince == 0) goodSince = now;
            if (now - goodSince > 20000) weakSpoken = false; // good for a while: a new weak spell is said again
        }
    }

    /** The glasses picked a mode (swipe and tap on the frame). Only between rides. */
    private void setSportFromGlasses(String v) {
        h.post(() -> {
            if (navigating) return;
            String to = Router.RUN.equals(v) ? Router.RUN : Router.RIDE;
            setSport(to);
            speak(Router.RUN.equals(to) ? L.t("已切换到跑步模式", "Running mode.") : L.t("已切换到骑行模式", "Cycling mode."));
        });
    }

    void setSport(String to) {
        sport = Router.RUN.equals(to) ? Router.RUN : Router.RIDE;
        getSharedPreferences("p", MODE_PRIVATE).edit().putString("sport", sport).apply();
        h.post(() -> {
            if (!navigating) sendIdle();
        });
    }

    /**
     * Road crossings for a running route come from a second free service (OpenStreetMap roads).
     * Tried three times, 20 s apart (each time every server in turn); if all fail, the runner is
     * told, and the ride goes on with turn prompts only.
     */
    private void loadCrossings(Route r) {
        if (!r.run() || r.crossings.length > 0) return;
        final int tryNo = ++crossingTries;
        net.execute(() -> {
            try {
                double[][] x = Crossings.fetch(r);
                r.crossings = x;
                Log.i(TAG, "crossings: " + x.length + " (try " + tryNo + ")");
                if (tryNo > CROSSING_WARN_TRY) h.post(() -> {
                    // They were announced as missing: say they are back.
                    if (navigating && route == r && !arrived) {
                        speak(L.t("过马路提醒已恢复", "Road crossing warnings are back."));
                        uiMsg = L.t("过马路提醒已恢复", "Crossing warnings are back");
                        msgUntil = SystemClock.elapsedRealtime() + 10000;
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "crossings (try " + tryNo + "): " + e);
                h.post(() -> {
                    if (!navigating || route != r || crossingTries != tryNo || arrived) return;
                    if (tryNo == CROSSING_WARN_TRY) {
                        // Never let the warnings go missing without a word.
                        speak(L.t("过马路提醒暂时不可用，请自己注意路口和来车",
                                "Road crossing warnings are unavailable. Watch for traffic at every junction."));
                        uiMsg = L.t("过马路提醒暂时不可用（地图服务繁忙）", "Crossing warnings unavailable (map service busy)");
                        msgUntil = SystemClock.elapsedRealtime() + 15000;
                    }
                    // The free map servers come and go (and a home network can be blocked while
                    // mobile data is not): keep trying for the whole run, gently.
                    if (tryNo >= CROSSING_MAX_TRIES) return;
                    h.postDelayed(() -> {
                        if (navigating && route == r && crossingTries == tryNo) loadCrossings(r);
                    }, tryNo < CROSSING_WARN_TRY ? 20000 : 60000);
                });
            }
        });
    }

    /** Called once a second: tells the rider when the glasses drop out mid-ride and when they are back. */
    private void watchGlasses() {
        boolean on = !link.clients.isEmpty();
        if (!navigating || arrived) {
            glassesSeen = on;
            glassesLostAt = 0;
            glassesLostSpoken = false;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (on) {
            if (glassesLostSpoken) speak(L.t("眼镜已重新连接", "Glasses reconnected."));
            glassesSeen = true;
            glassesLostAt = 0;
            glassesLostSpoken = false;
        } else if (glassesSeen) {
            if (glassesLostAt == 0) glassesLostAt = now;
            if (!glassesLostSpoken && now - glassesLostAt >= GLASSES_LOST_MS) {
                glassesLostSpoken = true;
                // With no glasses connected, speak() uses the phone's own speaker.
                speak(L.t("眼镜连接断开，正在重连。导航语音改由手机播报", "Glasses disconnected. Reconnecting. Voice prompts now play on the phone."));
                uiMsg = L.t("眼镜已断开，正在重连…", "Glasses disconnected. Reconnecting…");
                msgUntil = now + 10000;
            }
        }
    }

    private void reroute(double la, double lo) {
        Route r = route;
        if (r == null) return;
        rerouting = true;
        lastRerouteAt = SystemClock.elapsedRealtime();
        uiMsg = L.t("已偏离路线，正在重新规划…", "Off route. Rerouting…");
        // Retries happen every 12 s while off route; announce only the first one.
        if (!offAnnounced) speak(L.t("已偏离路线，正在重新规划", "Off route. Rerouting."));
        offAnnounced = true;
        final double dLat = r.destLat, dLon = r.destLon;
        final String dName = r.destName;
        net.execute(() -> {
            try {
                Route nr = Router.fetch(la, lo, dLat, dLon, dName, r.sport);
                h.post(() -> {
                    if (!navigating || arrived || route != r) return;
                    rerouting = false;
                    route = nr;
                    tracker.reset();
                    tracker.minMove = nr.run() ? 1.6 : 2;
                    crossingTries = 0;
                    loadCrossings(nr);
                    offCount = 0;
                    awayCount = 0;
                    uiMsg = "";
                    if (simulating) {
                        simAlong = 0;
                        simDetour = false;
                    }
                    sendRoute(nr);
                    if (!simulating) saveResume(nr);
                    speak(L.t("已重新规划路线", "Route updated.") + Router.spokenWarning(nr));
                    rerouteFailSpoken = false;
                });
            } catch (Exception e) {
                h.post(() -> {
                    if (!navigating || arrived || route != r) return;
                    rerouting = false;
                    uiMsg = L.t("重新规划失败，请检查手机网络", "Rerouting failed. Check the network.");
                    msgUntil = SystemClock.elapsedRealtime() + 8000;
                    if (!rerouteFailSpoken) speak(L.t("重新规划失败，请检查手机网络", "Rerouting failed. Check the phone's network."));
                    rerouteFailSpoken = true;
                });
            }
        });
    }

    private void sendRoute(Route r) {
        try {
            StringBuilder sb = new StringBuilder(r.size() * 24 + 128);
            sb.append("{\"type\":\"route\",\"rid\":").append(r.id)
                    .append(",\"total\":").append(Math.round(r.totalDist))
                    .append(",\"dest\":").append(JSONObject.quote(r.destName))
                    .append(",\"pts\":[");
            for (int i = 0; i < r.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('[').append(String.format(Locale.US, "%.6f,%.6f", r.lat[i], r.lon[i])).append(']');
            }
            sb.append("],\"steps\":");
            JSONArray st = new JSONArray();
            for (Route.Step s : r.steps) {
                if (s.silent || "depart".equals(s.type)) continue;
                JSONArray a = new JSONArray();
                a.put(s.lat);
                a.put(s.lon);
                a.put(Math.round(s.along));
                st.put(a);
            }
            sb.append(st.toString());
            sb.append(",\"x\":[");
            for (int i = 0; i < r.sideRoads.size(); i++) {
                double[] x = r.sideRoads.get(i);
                if (i > 0) sb.append(',');
                sb.append(String.format(Locale.US, "[%.6f,%.6f,%d]", x[0], x[1], Math.round(x[2])));
            }
            sb.append("]}");
            link.sendRoute(sb.toString());
        } catch (Exception e) {
            Log.w(TAG, "route: " + e);
        }
    }

    private void sendIdle() {
        try {
            Location l = last;
            JSONObject j = new JSONObject();
            j.put("type", "state");
            j.put("nav", false);
            j.put("gps", gpsGood());
            j.put("sport", sport);
            j.put("lang", L.en ? "en" : "zh");
            if (l != null) {
                j.put("lat", l.getLatitude());
                j.put("lon", l.getLongitude());
                j.put("acc", Math.round(l.hasAccuracy() ? l.getAccuracy() : 0));
                j.put("spd", round1(l.hasSpeed() ? l.getSpeed() : 0));
                j.put("brg", Math.round(l.hasBearing() ? l.getBearing() : 0));
            }
            link.sendState(j.toString());
            lastStateAt = SystemClock.elapsedRealtime();
        } catch (Exception e) {
            Log.w(TAG, "idle: " + e);
        }
    }

    private static android.media.AudioAttributes navAttrs() {
        return new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
    }

    /**
     * Remembers the destination of a real ride until it ends, so that if the system kills the app
     * mid-ride the user can pick the ride up again with one tap.
     */
    private void saveResume(Route r) {
        try {
            JSONObject o = new JSONObject();
            o.put("name", r.destName);
            o.put("lat", r.destLat);
            o.put("lon", r.destLon);
            o.put("t", System.currentTimeMillis());
            getSharedPreferences("p", MODE_PRIVATE).edit().putString("resume", o.toString()).apply();
        } catch (Exception ignored) {
        }
        // Keep the route itself too, so the ride can be continued even with no network.
        final String profile = Router.savedHeader(r), raw = r.raw;
        final java.io.File f = savedRouteFile(this);
        net.execute(() -> {
            try {
                if (raw == null || raw.isEmpty()) return;
                SavedRouteStore.write(f, profile + "\n" + raw);
            } catch (Exception e) {
                Log.w(TAG, "save route: " + e);
            }
        });
    }

    private void clearResume() {
        getSharedPreferences("p", MODE_PRIVATE).edit().remove("resume").apply();
        final java.io.File f = savedRouteFile(this);
        try {
            net.execute(() -> {
                try {
                    SavedRouteStore.clear(f);
                } catch (Exception e) {
                    Log.w(TAG, "clear saved route: " + e);
                }
            });
        } catch (Exception ignored) {
        }
    }

    static java.io.File savedRouteFile(android.content.Context c) {
        return new java.io.File(c.getFilesDir(), "last-route.txt");
    }

    /** The route saved by the unfinished ride, or null. Network-free; call off the main thread. */
    static Route loadSavedRoute(android.content.Context c, String destName, double lat, double lon) {
        try {
            java.io.File f = savedRouteFile(c);
            if (!f.exists() || f.length() > 8 * 1024 * 1024) return null;
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            int nl = s.indexOf('\n');
            if (nl <= 0) return null;
            Route r = Router.fromSaved(s.substring(nl + 1), s.substring(0, nl), destName, lat, lon);
            // Only if it really leads to the same place.
            return r.endsNear(lat, lon, 500) ? r : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Voice follows the app language; falls back to the phone's default voice if it is missing. */
    private void applyTtsLang() {
        try {
            int r = tts.setLanguage(L.en ? Locale.US : Locale.SIMPLIFIED_CHINESE);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault());
            }
        } catch (Exception ignored) {
        }
    }

    void setLang(String setting) {
        getSharedPreferences("p", MODE_PRIVATE).edit().putString("lang", setting).apply();
        L.apply(setting);
        if (ttsReady) applyTtsLang();
        h.post(() -> {
            notifTitle = null;
            if (!navigating) {
                updateNotif(idleTitle(), idleText());
                sendIdle();
            }
        });
    }

    void setVoiceOnGlasses(boolean on) {
        voiceOnGlasses = on;
        getSharedPreferences("p", MODE_PRIVATE).edit().putBoolean("voiceGlasses", on).apply();
    }

    void setEcoScreen(boolean on) {
        ecoScreen = on;
        getSharedPreferences("p", MODE_PRIVATE).edit().putBoolean("eco", on).apply();
    }

    /**
     * Speaks on the glasses' speaker when they are connected and that option is on (the phone is
     * usually in a pocket while riding); otherwise on the phone, briefly ducking any music.
     */
    /** Text of each clip being made for the glasses, by file. */
    private final java.util.Map<String, String> clipText = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger audioSeq = new java.util.concurrent.atomic.AtomicInteger();
    private volatile int latestClip;
    /** After a clip did not reach the glasses in time, prompts play on the phone until then. */
    private volatile long glassesSlowUntil;
    /** A prompt must be on the glasses this soon after it is ready, or the phone says it. */
    static final long CLIP_DEADLINE_MS = 2500;
    static final long SLOW_BACKOFF_MS = 60000;

    /**
     * The speech engine must answer a prompt this soon. Android can drop the app's connection to
     * the engine after a long idle time; every prompt then fails without a sound, so a prompt with
     * no answer restarts the engine and is said again on the phone.
     */
    static final long TTS_STALL_MS = 4000;
    static final long TTS_RESTART_GAP_MS = 8000;
    private volatile String ttsWaitId;
    private volatile boolean ttsMoved;
    private volatile long ttsRestartAt;
    /** A prompt to say as soon as a (re)started engine is ready. */
    private volatile String ttsRetry;
    private volatile long ttsLastOk;
    static final long TTS_IDLE_MS = 10 * 60 * 1000;

    private void initTts() {
        ttsReady = false;
        final TextToSpeech[] box = new TextToSpeech[1];
        box[0] = new TextToSpeech(this, st -> {
            TextToSpeech t = box[0];
            if (t == null || t != tts) return; // replaced by a newer engine
            if (st != TextToSpeech.SUCCESS) {
                Log.w(TAG, "tts init failed: " + st);
                return;
            }
            applyTtsLang();
            t.setAudioAttributes(navAttrs());
            t.setOnUtteranceProgressListener(utterances);
            ttsReady = true;
            Log.i(TAG, "tts ready");
            String again = ttsRetry;
            ttsRetry = null;
            if (again != null && voiceOn) speakOnPhone(again);
        });
        tts = box[0];
    }

    /** Restarts the speech engine (at most every few seconds); text is said once it is ready. */
    private void restartTts(String why, String text) {
        if (text != null) ttsRetry = text;
        long now = SystemClock.elapsedRealtime();
        long since = now - ttsRestartAt;
        if (since < TTS_RESTART_GAP_MS) {
            // An engine still starting says ttsRetry when ready; a started one that already
            // failed again is restarted once the gap is over.
            if (ttsReady) h.postDelayed(() -> {
                if (ttsRetry != null) restartTts(why, null);
            }, TTS_RESTART_GAP_MS - since + 50);
            return;
        }
        ttsRestartAt = now;
        Log.w(TAG, "tts restart: " + why);
        TextToSpeech old = tts;
        try {
            if (old != null) old.shutdown();
        } catch (Exception ignored) {
        }
        initTts();
    }

    /** Expects the engine to act on utterance id soon; if it does not, restarts it. */
    private void watchTts(final String id, final String text) {
        ttsWaitId = id;
        ttsMoved = false;
        h.postDelayed(() -> {
            if (id.startsWith("g:")) {
                // A clip not made in time is said on the phone, whether or not the engine is stuck.
                if (clipText.remove(id.substring(2)) == null) return;
                if (ttsMoved || !id.equals(ttsWaitId)) {
                    Log.w(TAG, "tts slow: phone speaks");
                    speakOnPhone(text);
                    return;
                }
            } else if (ttsMoved || !id.equals(ttsWaitId)) {
                return;
            }
            restartTts("no answer in " + TTS_STALL_MS + " ms", text);
        }, TTS_STALL_MS);
    }

    private void ttsHeard(String id) {
        if (id != null && id.equals(ttsWaitId)) ttsMoved = true;
    }

    private void speak(String s) {
        Log.i(TAG, "say: " + s);
        if (!voiceOn) {
            Log.i(TAG, "voice prompts are off: not said");
            return;
        }
        if (!ttsReady) {
            restartTts("not ready", s);
            return;
        }
        try {
            if (voiceOnGlasses && !link.clients.isEmpty() && SystemClock.elapsedRealtime() >= glassesSlowUntil) {
                java.io.File f = new java.io.File(getCacheDir(), "say" + (clipSeq++ % 4) + ".wav");
                Bundle p = new Bundle();
                String id = "g:" + f.getAbsolutePath();
                clipText.put(f.getAbsolutePath(), s);
                watchTts(id, s);
                int r = tts.synthesizeToFile(s, p, f, id);
                if (r == TextToSpeech.SUCCESS) return;
                Log.w(TAG, "tts refused a clip: " + r);
                clipText.remove(f.getAbsolutePath());
            }
            speakOnPhone(s);
        } catch (Exception e) {
            Log.w(TAG, "speak: " + e);
            restartTts("speak: " + e, s);
        }
    }

    private final android.speech.tts.UtteranceProgressListener utterances =
            new android.speech.tts.UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                    ttsHeard(id);
                    if (id != null && id.startsWith("q")) {
                        try {
                            audio.requestAudioFocus(focusReq);
                        } catch (Exception ignored) {
                        }
                    }
                }

                @Override
                public void onDone(String id) {
                    ttsHeard(id);
                    ttsLastOk = SystemClock.elapsedRealtime();
                    if (id == null) return;
                    if (id.startsWith("q")) {
                        releaseFocus();
                    } else if (id.startsWith("g:")) {
                        sendClip(new java.io.File(id.substring(2)));
                    }
                }

                @Override
                public void onError(String id) {
                    ttsHeard(id);
                    Log.w(TAG, "tts error: " + id);
                    if (id != null && id.startsWith("q")) releaseFocus();
                    if (id != null && id.startsWith("g:")) {
                        // The clip for the glasses could not be made: say it on the phone.
                        String text = clipText.remove(id.substring(2));
                        if (text != null) speakOnPhone(text);
                    }
                }
            };

    private void releaseFocus() {
        try {
            audio.abandonAudioFocusRequest(focusReq);
        } catch (Exception ignored) {
        }
    }

    /** Sends a synthesized prompt to the glasses as 16-bit mono PCM (downsampled to keep it small). */
    /**
     * Sends a synthesized prompt to the glasses, small (4-bit, 8 kHz) and in confirmed pieces. If
     * the glasses do not have all of it within CLIP_DEADLINE_MS, the phone says it instead (a
     * prompt that arrives after the turn is worse than one from the phone's speaker), and keeps
     * the voice on the phone for a minute before trying the glasses again.
     */
    private void sendClip(java.io.File f) {
        String text = clipText.remove(f.getAbsolutePath());
        if (text == null) {
            // Too late: the phone has already said this one.
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return;
        }
        try {
            byte[] wav = java.nio.file.Files.readAllBytes(f.toPath());
            Wav.Pcm pcm = Wav.parse(wav);
            if (pcm == null) {
                if (text != null) speakOnPhone(text);
                return;
            }
            short[] smp = new short[pcm.data.length / 2];
            for (int i = 0; i < smp.length; i++) smp[i] = (short) ((pcm.data[2 * i] & 0xFF) | (pcm.data[2 * i + 1] << 8));
            smp = com.qixing.hud.common.Adpcm.resample(smp, pcm.rate, CLIP_RATE);
            byte[] adpcm = com.qixing.hud.common.Adpcm.encode(smp);
            final int id = audioSeq.incrementAndGet();
            latestClip = id;
            link.sendAudio(id, CLIP_RATE, adpcm);
            Log.i(TAG, "clip " + id + ": " + adpcm.length + " B");
            final String say = text;
            h.postDelayed(() -> {
                if (link.delivered(id)) return;
                link.cancelAudio(id);
                if (id != latestClip || say == null) return; // replaced by a newer prompt
                Log.i(TAG, "clip " + id + " late: phone speaks");
                glassesSlowUntil = SystemClock.elapsedRealtime() + SLOW_BACKOFF_MS;
                speakOnPhone(say);
            }, CLIP_DEADLINE_MS);
        } catch (Throwable t) {
            Log.w(TAG, "clip: " + t);
            if (text != null) speakOnPhone(text);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    static final int CLIP_RATE = 8000;

    private void speakOnPhone(String s) {
        if (!ttsReady) {
            restartTts("not ready", s);
            return;
        }
        try {
            String id = "q" + SystemClock.elapsedRealtime();
            watchTts(id, s);
            int r = tts.speak(s, TextToSpeech.QUEUE_FLUSH, null, id);
            if (r != TextToSpeech.SUCCESS) restartTts("speak refused: " + r, s);
        } catch (Exception e) {
            Log.w(TAG, "speak: " + e);
            restartTts("speak: " + e, s);
        }
    }

    private static String idleTitle() {
        return L.t("骑行/跑步 运行中", "Bike/Run is running");
    }

    private static String idleText() {
        return L.t("眼镜可通过热点或蓝牙连接", "Glasses connect by hotspot or Bluetooth");
    }

    /** Spoken total distance. */
    private static String sayDist(double m) {
        return m >= 1000 ? String.format(Locale.US, "%.1f kilometers", m / 1000) : Math.round(m / 10.0) * 10 + " meters";
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
