import com.car.talk.IgnitionEventRouter;
import com.car.talk.IgnitionStateMachine;
import com.car.talk.PowerStateMachine;
import com.car.talk.VehicleSoundScheduler;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 车辆音效纯逻辑自检（标准 JVM，不依赖 Android / 车机）。
 *
 *   1) 合成场景：基线不触发、ON_ONLY 不触发、ON_IGNITED 触发一次、1s 去抖、
 *      ready 或 engine 任一、OFF 去抖、冷启动补播、pending 一次后清除、
 *      手动打开无 pending 不补播、通道忙丢弃。
 *   2) 回放 power-probe 实车 CSV（250ms 重建流），核对点火/熄火事件序列。
 */
public final class VehicleSoundCheck {
    private static int pass = 0, fail = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("[PASS] " + name + (detail.isEmpty() ? "" : " — " + detail)); }
        else { fail++; System.out.println("[FAIL] " + name + (detail.isEmpty() ? "" : " — " + detail)); }
    }

    /** 内存 pending 标记 */
    private static final class MemStore implements VehicleSoundScheduler.PendingStore {
        boolean pending;
        @Override public boolean isPending() { return pending; }
        @Override public void setPending(boolean p) { pending = p; }
    }

    private static final class Rig {
        final IgnitionEventRouter router = new IgnitionEventRouter();
        final MemStore store = new MemStore();
        final VehicleSoundScheduler sched;
        final List<String> played = new ArrayList<String>();
        boolean busy = false;
        Rig(boolean fromBoot) { sched = new VehicleSoundScheduler(store, fromBoot); }
        VehicleSoundScheduler.Action offer(long t, String pm, String en, String rd) {
            IgnitionEventRouter.Sample s = router.offer(t, pm, en, rd);
            VehicleSoundScheduler.Action a = sched.onSample(s, busy);
            if (a.isPlay()) played.add(a.type + "@" + t + (busy ? "(busy)" : ""));
            return a;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("[1] 合成场景");
        // 手动打开 App，车辆已 ON 且 ready=1 持续：基线建立 + 1s 后 ON_IGNITED，但未武装，不播
        Rig r = new Rig(false);
        r.offer(0, "2", "0", "1");
        r.offer(250, "2", "0", "1");
        r.offer(500, "2", "0", "1");
        r.offer(750, "2", "0", "1");
        VehicleSoundScheduler.Action a = r.offer(1000, "2", "0", "1");
        check("手动启动时已在运行：不补播", r.played.isEmpty(), "played=" + r.played + " action=" + a);

        // 真实熄火：2→0 持续 500ms → PLAY_STOP + pending
        r.offer(1250, "0", "15", "0");
        r.offer(1500, "0", "15", "0");
        a = r.offer(1750, "0", "15", "0");
        check("熄火去抖 500ms 后 PLAY_STOP", VehicleSoundScheduler.PLAY_STOP.equals(a.type) && r.played.size() == 1, "a=" + a + " played=" + r.played);
        check("熄火后 pending=true", r.store.isPending() && r.sched.pending(), "pending=" + r.store.isPending());

        // 只通电（ON_ONLY）：不播
        r.offer(2000, "2", "0", "0");
        r.offer(2250, "2", "0", "0");
        a = r.offer(2500, "2", "0", "0");
        check("只通电 ON_ONLY 不播", r.played.size() == 1 && !a.isPlay(), "played=" + r.played);
        // ready=1 只闪一下（不足 1s）又回 0：不播
        r.offer(2750, "2", "0", "1");
        r.offer(3000, "2", "0", "1");
        r.offer(3250, "2", "0", "0");
        r.offer(3500, "2", "0", "0");
        check("ready 抖动不足 1s 不播", r.played.size() == 1, "played=" + r.played);
        // ready=1 连续 1s → PLAY_START，pending 清除，且只播一次
        r.offer(3750, "2", "0", "1");
        r.offer(4000, "2", "0", "1");
        r.offer(4250, "2", "0", "1");
        r.offer(4500, "2", "0", "1");
        a = r.offer(4750, "2", "0", "1");
        check("ready=1 连续 1s → PLAY_START", VehicleSoundScheduler.PLAY_START.equals(a.type) && r.played.size() == 2, "a=" + a + " played=" + r.played);
        check("补播后 pending 清除", !r.store.isPending(), "");
        r.offer(5000, "2", "0", "1");
        r.offer(10000, "2", "0", "1");
        check("同一点火周期不重复播", r.played.size() == 2, "played=" + r.played);

        // engine_state=2 单独也能触发（ready=0）
        Rig e = new Rig(false);
        e.offer(0, "0", "15", "0");
        e.offer(250, "2", "0", "0");
        e.offer(500, "2", "0", "0");
        e.offer(750, "2", "0", "0");
        e.offer(1000, "2", "2", "0");
        e.offer(1250, "2", "2", "0");
        e.offer(1500, "2", "2", "0");
        e.offer(1750, "2", "2", "0");
        a = e.offer(2000, "2", "2", "0");
        check("engine_state=2 连续 1s → PLAY_START", VehicleSoundScheduler.PLAY_START.equals(a.type) && e.played.size() == 1, "a=" + a + " played=" + e.played);

        // 冷启动（from_boot=true）：FIRST_READ ON + 最终 ON_IGNITED → 补播一次
        Rig b = new Rig(true);
        b.offer(0, "2", "0", "0");
        b.offer(250, "2", "0", "1");
        b.offer(500, "2", "0", "1");
        b.offer(750, "2", "0", "1");
        b.offer(1000, "2", "0", "1");
        a = b.offer(1250, "2", "0", "1");
        check("冷启动 FIRST_READ=ON 点火态 → PLAY_START 一次", VehicleSoundScheduler.PLAY_START.equals(a.type) && b.played.size() == 1, "a=" + a + " played=" + b.played);
        b.offer(1500, "2", "0", "1");
        check("冷启动补播只一次", b.played.size() == 1, "played=" + b.played);

        // 冷启动后车处于 OFF：清 pending、不补播
        Rig o = new Rig(true);
        o.store.pending = true;
        o.offer(0, "0", "15", "0");
        check("冷启动 FIRST_READ=OFF 清 pending 不播", !o.store.isPending() && o.played.isEmpty(), "played=" + o.played);

        // 通道忙：熄火事件仍置 pending，但不排队重试
        Rig busy = new Rig(false);
        busy.offer(0, "2", "0", "0");
        busy.busy = true;
        busy.offer(250, "0", "15", "0");
        busy.offer(500, "0", "15", "0");
        a = busy.offer(750, "0", "15", "0");
        check("通道忙时熄火丢弃、pending 仍置位", !a.isPlay() && "busy".equals(a.reason) && busy.store.isPending(), "a=" + a + " pending=" + busy.store.isPending());
        busy.busy = false;
        busy.offer(1000, "0", "15", "0");
        check("通道恢复后不重试旧事件", busy.played.isEmpty(), "played=" + busy.played);

        // 首次基线为 OFF，随后真实 ON→ON_IGNITED：要播
        Rig off = new Rig(false);
        off.offer(0, "0", "15", "0");
        off.offer(2500, "2", "0", "0");
        off.offer(3000, "2", "0", "0");
        off.offer(5000, "2", "0", "1");
        off.offer(5500, "2", "0", "1");
        off.offer(6000, "2", "0", "1");
        off.offer(6500, "2", "0", "1");
        a = off.offer(7000, "2", "0", "1");
        check("OFF 基线 → 真实上电点火 → PLAY_START 一次", off.played.size() == 1 && off.played.get(0).startsWith(VehicleSoundScheduler.PLAY_START), "played=" + off.played);

        System.out.println("\n[2] 回放实车 CSV");
        String base = args.length > 0 ? args[0] : "test/fixtures";
        if (!base.endsWith("/")) base += "/";
        replay(base + "/power_20261230_045101_live.csv", false, 2, 2);
        replay(base + "/power_20261230_042846_live.csv", false, 2, 3);
        replay(base + "/power_20261230_034851.csv", false, 1, 1);
        replay(base + "/power_20261230_025827.csv", false, 0, 1);
        replay(base + "/power_20261230_031016.csv", true, 1, 0);

        System.out.println(fail == 0 ? "\nALL PASS (" + pass + ")" : "\nFAILURES=" + fail + " / " + (pass + fail));
        if (fail != 0) System.exit(1);
    }

    /** 回放 power-probe CSV：只取 3 个 key 的变化行，按 250ms 重建连续流。 */
    private static void replay(String path, boolean fromBoot, int expectStart, int expectStop) throws Exception {
        List<long[]> times = new ArrayList<long[]>();
        List<String[]> vals = new ArrayList<String[]>();
        BufferedReader r = new BufferedReader(new FileReader(path));
        try {
            String line = r.readLine();
            String[] h = splitCsv(line);
            int iEl = col(h, "elapsed_ms"), iKey = col(h, "key"), iRaw = col(h, "raw");
            while ((line = r.readLine()) != null) {
                String[] c = splitCsv(line);
                if (c.length <= Math.max(iEl, Math.max(iKey, iRaw))) continue;
                String k = strip(c[iKey]);
                if (!"car.basic.power_mode".equals(k) && !"car.basic.engine_state".equals(k)
                        && !"car.basic.driving_ready_state".equals(k)) continue;
                times.add(new long[]{Long.parseLong(strip(c[iEl]))});
                vals.add(new String[]{k, strip(c[iRaw])});
            }
        } finally { r.close(); }
        if (times.isEmpty()) { check(path, false, "no key rows"); return; }
        long t0 = times.get(0)[0], tEnd = times.get(times.size() - 1)[0];
        Map<String, String> cur = new HashMap<String, String>();
        IgnitionEventRouter router = new IgnitionEventRouter();
        MemStore store = new MemStore();
        VehicleSoundScheduler sched = new VehicleSoundScheduler(store, fromBoot);
        List<String> played = new ArrayList<String>();
        List<String> states = new ArrayList<String>();
        int idx = 0;
        String lastIgn = null;
        for (long t = t0; t <= tEnd + 2000; t += 250L) {
            while (idx < times.size() && times.get(idx)[0] <= t) {
                cur.put(vals.get(idx)[0], vals.get(idx)[1]);
                idx++;
            }
            IgnitionEventRouter.Sample s = router.offer(t - t0, cur.get("car.basic.power_mode"),
                    cur.get("car.basic.engine_state"), cur.get("car.basic.driving_ready_state"));
            VehicleSoundScheduler.Action a = sched.onSample(s, false);
            if (a.isPlay()) played.add(a.type + "@" + ((t - t0) / 1000.0) + "s");
            if (s.ignition != null && !s.ignition.equals(lastIgn)) {
                states.add(s.ignition + "@" + ((t - t0) / 1000.0) + "s");
                lastIgn = s.ignition;
            }
        }
        int start = 0, stop = 0;
        for (String p : played) {
            if (p.startsWith(VehicleSoundScheduler.PLAY_START)) start++;
            if (p.startsWith(VehicleSoundScheduler.PLAY_STOP)) stop++;
        }
        System.out.println("  " + path.substring(path.lastIndexOf('/') + 1) + " fromBoot=" + fromBoot);
        System.out.println("    ignition: " + states);
        System.out.println("    played:   " + played);
        check(path.substring(path.lastIndexOf('/') + 1) + " 事件序列",
                start == expectStart && stop == expectStop,
                "start=" + start + "/" + expectStart + " stop=" + stop + "/" + expectStop + " played=" + played);
    }

    private static int col(String[] h, String name) {
        for (int i = 0; i < h.length; i++) if (name.equals(strip(h[i]))) return i;
        return -1;
    }

    private static String strip(String s) { return s == null ? "" : s.replace("\"", "").trim(); }

    private static String[] splitCsv(String line) {
        List<String> out = new ArrayList<String>();
        boolean q = false;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') { q = !q; sb.append(ch); }
            else if (ch == ',' && !q) { out.add(sb.toString()); sb.setLength(0); }
            else sb.append(ch);
        }
        out.add(sb.toString());
        return out.toArray(new String[0]);
    }
}
