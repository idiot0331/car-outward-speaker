package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

/**
 * 车辆电源 / 点火监视器：把 power-probe 验证过的只读链路搬进主 App，并驱动车辆音效。
 *
 * 每 250ms 读三个 key（全部经 com.beantechs.adapterservice 事务码 3 getData，只读、零权限）：
 *   car.basic.power_mode           主信号（0=OFF，2=ON，3=瞬时过渡）
 *   car.basic.engine_state         发动机（2=RUNNING）
 *   car.basic.driving_ready_state  READY（1=就绪，PHEV 走 HCU 分支）
 * 采样 → {@link IgnitionEventRouter} → {@link VehicleSoundScheduler} → 回调 Listener。
 *
 * 不依赖 Activity：进程里只要有 TalkHost（Activity 或 VehicleSoundService）就能跑。
 * 连不上 adapterservice 时每 2s 重试，不崩溃、不阻塞；拿不到信号的车上静默降级。
 */
public final class VehicleSoundMonitor {
    private static final String TAG = "VehicleSound";
    public static final String PREFS = "cartalk";
    public static final String K_ENABLED = "vs_enabled";
    public static final String K_START_ID = "vs_start_id";
    public static final String K_STOP_ID = "vs_stop_id";
    public static final String K_PENDING = "pending_start_sound";
    public static final String K_FROM_BOOT = "vs_from_boot";

    public static final String KEY_POWER = "car.basic.power_mode";
    public static final String KEY_ENGINE = "car.basic.engine_state";
    public static final String KEY_READY = "car.basic.driving_ready_state";

    public static final long POLL_MS = 250L;
    private static final long RETRY_MS = 2000L;

    public interface Listener {
        void onVehicleSoundAction(String actionType, String reason);
        void onVehicleState(String ignition, int powerStable, String engineRaw, String readyRaw);
    }

    /** TalkHost 实现这个接口，让监视器在采样线程里问「通道现在能不能播」。 */
    public interface BusyQuery {
        boolean isChannelBusy();
    }

    private static VehicleSoundMonitor instance;

    private final Context app;
    private final SharedPreferences sp;
    private final PlatformAdapterClient client = new PlatformAdapterClient();
    private volatile Listener listener;
    private IgnitionEventRouter router = new IgnitionEventRouter();
    private VehicleSoundScheduler scheduler;
    private volatile boolean running;
    private Thread thread;
    private volatile String lastIgnition = "";
    private volatile int lastPowerStable = PowerStateMachine.UNKNOWN;
    private volatile String lastEngine = "";
    private volatile String lastReady = "";
    private volatile String lastAction = "";
    private volatile String lastReason = "";

    private VehicleSoundMonitor(Context ctx) {
        this.app = ctx.getApplicationContext();
        this.sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 进程内单例；Activity 与 VehicleSoundService 共用同一个监视器，避免两条轮询线程。 */
    public static synchronized VehicleSoundMonitor get(Context ctx, Listener l) {
        if (instance == null) instance = new VehicleSoundMonitor(ctx);
        if (l != null) instance.listener = l;
        return instance;
    }

    public static synchronized VehicleSoundMonitor peek() { return instance; }

    public void setListener(Listener l) { this.listener = l; }

    public synchronized void start(boolean fromBoot) {
        if (running) return;
        if (!sp.getBoolean(K_ENABLED, false)) {
            Log.w(TAG, "监视未启动：vs_enabled=false");
            return;
        }
        running = true;
        router = new IgnitionEventRouter();
        scheduler = new VehicleSoundScheduler(new VehicleSoundScheduler.PendingStore() {
            @Override public boolean isPending() { return sp.getBoolean(K_PENDING, false); }
            @Override public void setPending(boolean pending) { sp.edit().putBoolean(K_PENDING, pending).apply(); }
        }, fromBoot);
        if (fromBoot) sp.edit().putBoolean(K_FROM_BOOT, false).apply();
        final boolean boot = fromBoot;
        thread = new Thread(new Runnable() {
            @Override public void run() { loop(boot); }
        }, "vehicle-sound-monitor");
        thread.setDaemon(true);
        thread.start();
        Log.w(TAG, "监视启动 fromBoot=" + boot + " pending=" + sp.getBoolean(K_PENDING, false));
    }

    public synchronized void stop() {
        running = false;
        if (thread != null) { thread.interrupt(); thread = null; }
        client.disconnect();
        Log.w(TAG, "监视停止");
    }

    public boolean isRunning() { return running; }
    public String lastIgnition() { return lastIgnition; }
    public int lastPowerStable() { return lastPowerStable; }
    public String lastEngine() { return lastEngine; }
    public String lastReady() { return lastReady; }
    public String lastAction() { return lastAction; }
    public String lastReason() { return lastReason; }
    public boolean pending() { return sp.getBoolean(K_PENDING, false); }

    private void loop(boolean fromBoot) {
        long t0 = SystemClock.elapsedRealtime();
        boolean connected = false;
        long lastConnectTry = 0L;
        while (running) {
            long now = SystemClock.elapsedRealtime();
            if (!connected && now - lastConnectTry >= RETRY_MS) {
                lastConnectTry = now;
                connected = client.connect();
                if (!connected) Log.w(TAG, "连接 adapterservice 失败: " + client.lastConnectError());
                else Log.w(TAG, "已连接 adapterservice desc=" + client.descriptor());
            }
            String pm = null, en = null, rd = null;
            boolean allNull = true;
            if (connected && client.isConnected()) {
                try {
                    pm = client.getData(app.getPackageName(), KEY_POWER);
                    en = client.getData(app.getPackageName(), KEY_ENGINE);
                    rd = client.getData(app.getPackageName(), KEY_READY);
                    allNull = pm == null && en == null && rd == null;
                } catch (Throwable t) {
                    Log.w(TAG, "getData 异常: " + t);
                    client.disconnect();
                    connected = false;
                }
            }
            if (!allNull) {
                IgnitionEventRouter.Sample s = router.offer(now - t0, pm, en, rd);
                lastIgnition = s.ignition;
                lastPowerStable = s.powerStable;
                lastEngine = s.engineRaw;
                lastReady = s.readyRaw;
                if (s.firstRead || s.baseline || s.powerEvent != null || s.igniteOn) {
                    Log.w(TAG, "sample t=" + s.t + " pm=" + pm + " en=" + s.engineRaw + " rd=" + s.readyRaw
                            + " stable=" + PowerStateMachine.stableName(s.powerStable)
                            + " ign=" + s.ignition + (s.firstRead ? " FIRST_READ" : "")
                            + (s.powerEvent != null ? " " + s.powerEvent : "")
                            + (s.igniteOn ? " IGNITE_ON" : ""));
                }
                Listener l = listener;
                boolean busy = l instanceof BusyQuery && ((BusyQuery) l).isChannelBusy();
                VehicleSoundScheduler.Action a = scheduler.onSample(s, busy);
                if (!VehicleSoundScheduler.NONE.equals(a.type)) {
                    lastAction = a.type;
                    lastReason = a.reason;
                    Log.w(TAG, "ACTION " + a + " ign=" + s.ignition);
                    if (l != null) {
                        try { l.onVehicleSoundAction(a.type, a.reason); }
                        catch (Throwable t) { Log.w(TAG, "listener 异常: " + t); }
                    }
                }
                if (l != null) {
                    try { l.onVehicleState(s.ignition, s.powerStable, s.engineRaw, s.readyRaw); }
                    catch (Throwable ignore) { }
                }
            }
            try { Thread.sleep(POLL_MS); } catch (InterruptedException e) { break; }
        }
    }
}
