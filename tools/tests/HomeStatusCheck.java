import io.github.doubaoa11y.BootGuardPolicy;
import io.github.doubaoa11y.ConfigSpec;
import io.github.doubaoa11y.ModuleRuntime;
import io.github.doubaoa11y.patch.ApkPatcher.DoubaoStatus;
import io.github.doubaoa11y.patch.ApkPatcher.PatchKind;
import io.github.doubaoa11y.ui.HomeStatusPolicy;
import io.github.doubaoa11y.ui.HomeStatusPolicy.Action;
import io.github.doubaoa11y.ui.HomeStatusPolicy.Decision;
import io.github.doubaoa11y.ui.HomeStatusPolicy.Receipt;
import io.github.doubaoa11y.ui.HomeStatusPolicy.ReceiptKind;
import io.github.doubaoa11y.ui.PatchWizardPolicy;
import io.github.doubaoa11y.ui.StatusProbeQueue;
import java.util.Collections;

class HomeStatusCheck {
    private static final int CURRENT = ConfigSpec.MODULE_VERSION_CODE;
    private static final Receipt NO_REPLY = new Receipt(ReceiptKind.NO_REPLY, "", null, null, null);
    private static final Receipt FAILED = new Receipt(ReceiptKind.SEND_FAILED, "解释词超过容量", null, null, null);

    private static Receipt reply(Integer version, ModuleRuntime mode) {
        return new Receipt(ReceiptKind.SUCCESS, "模块已生效", version, mode, true);
    }

    private static Decision decide(PatchKind kind, boolean matches, Receipt receipt) {
        DoubaoStatus disk = new DoubaoStatus(kind, 10, "test", true, null, Collections.emptyList(),
                -1, matches, "apk-snapshot", kind == PatchKind.LOCAL_INTEGRATED, "指纹读取失败");
        return HomeStatusPolicy.INSTANCE.decide(disk, receipt, true);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void expect(Decision d, Action action, String... fragments) {
        check(d.getAction() == action, "unexpected action: " + d);
        for (String text : fragments) check(d.getText().contains(text), "missing " + text + ": " + d);
        if (d.getWarning() != null) {
            check(d.getText().startsWith(d.getWarning() + "\n当前版本"), "warning order: " + d);
            check(!d.getText().contains("模块已生效"), "stale success: " + d);
            check(d.getConclusive(), "confirmed mismatch must reach upgrade handler");
        }
    }

    public static void main(String[] args) {
        expect(decide(PatchKind.NOT_INSTALLED, false, NO_REPLY), null, "未安装豆包输入法", "应用商店");
        expect(decide(PatchKind.ORIGINAL, false, NO_REPLY), Action.WIZARD, "官方版豆包输入法", "注入无障碍模块", "LSPosed");
        expect(decide(PatchKind.MANAGER, false, NO_REPLY), null, "LSPatch", "弹出");
        for (PatchKind integrated : new PatchKind[]{PatchKind.LOCAL_INTEGRATED, PatchKind.EXTERNAL_INTEGRATED}) {
            Decision waiting = decide(integrated, true, NO_REPLY);
            expect(waiting, null, "已经装进豆包输入法", "切换", "键盘");
            check(!waiting.getConclusive() && waiting.getWarning() == null, "no reply consumed upgrade");
            Action repair = integrated == PatchKind.LOCAL_INTEGRATED ? Action.INJECT : Action.EXTERNAL_GUIDE;
            for (Receipt receipt : new Receipt[]{NO_REPLY, FAILED, reply(CURRENT, null), reply(CURRENT - 1, null),
                    reply(null, null), reply(CURRENT - 1, ModuleRuntime.UNKNOWN)}) {
                Decision mismatch = decide(integrated, false, receipt);
                expect(mismatch, repair, "不一致");
                check(!mismatch.getText().contains("强行停止"), "integrated advised force-stop");
            }
            Decision stale = decide(integrated, true, reply(CURRENT - 1, ModuleRuntime.INTEGRATED));
            expect(stale, repair, "不一致");
            if (integrated == PatchKind.EXTERNAL_INTEGRATED) {
                expect(stale, repair, "原来的修补工具", "备份与恢复", "卸载", "重新注入");
            } else {
                check("apk-snapshot".equals(stale.getStaleRuntimeSource()), "lost stale process evidence");
            }
        }
        for (Receipt receipt : new Receipt[]{NO_REPLY, FAILED, reply(CURRENT - 1, ModuleRuntime.ROOT)}) {
            Decision unknown = decide(PatchKind.UNKNOWN, false, receipt);
            expect(unknown, Action.RETRY, "暂时无法检测", "指纹读取失败");
            check(!unknown.getConclusive() && unknown.getWarning() == null, "unknown consumed upgrade");
        }
        for (PatchKind kind : PatchKind.values()) {
            if (kind == PatchKind.UNKNOWN || kind == PatchKind.NOT_INSTALLED) continue;
            Decision failed = decide(kind, true, FAILED);
            expect(failed, Action.RETRY, "联系豆包输入法失败", "解释词超过容量");
            check(!failed.getConclusive(), "send failure consumed upgrade");
            Decision legacy = decide(kind, true, reply(null, null));
            expect(legacy, Action.RETRY, "没查到模块版本");
            check(!legacy.getConclusive(), "legacy consumed upgrade");
        }
        expect(decide(PatchKind.ORIGINAL, false, reply(CURRENT - 1, ModuleRuntime.ROOT)), Action.FORCE_STOP, "强行停止");
        expect(decide(PatchKind.MANAGER, false, reply(CURRENT - 1, null)), Action.FORCE_STOP, "强行停止");
        expect(decide(PatchKind.ORIGINAL, false, reply(CURRENT + 1, null)), Action.RETRY, "更新");
        expect(decide(PatchKind.ORIGINAL, false, reply(CURRENT - 1, ModuleRuntime.INTEGRATED)), Action.RETRY, "状态异常");
        expect(decide(PatchKind.ORIGINAL, false, reply(CURRENT - 1, ModuleRuntime.UNKNOWN)), Action.RETRY, "状态异常");
        expect(decide(PatchKind.LOCAL_INTEGRATED, true, reply(CURRENT, null)), null, "模块已生效");
        expect(decide(PatchKind.MANAGER, false, new Receipt(ReceiptKind.SUCCESS, "读屏没开", CURRENT,
                ModuleRuntime.MANAGER, false)), Action.ACCESSIBILITY, "读屏没开");

        check(wizard(PatchKind.UNKNOWN, false, false, true) == PatchWizardPolicy.Stage.RETRY, "unknown offered install");
        check(wizard(PatchKind.LOCAL_INTEGRATED, true, true, false) == PatchWizardPolicy.Stage.GENERATE_HOT_UPDATE,
                "stale process shown as ready");
        check(wizard(PatchKind.LOCAL_INTEGRATED, true, true, true) == PatchWizardPolicy.Stage.INSTALL_HOT_UPDATE,
                "prepared resync lost");
        check(wizard(PatchKind.LOCAL_INTEGRATED, true, false, true) == PatchWizardPolicy.Stage.INTEGRATED_READY,
                "stale repair after install");
        check(wizard(PatchKind.EXTERNAL_INTEGRATED, true, true, true) == PatchWizardPolicy.Stage.OTHER_PATCHED_UNINSTALL,
                "external package offered local update");
        checkOfficialA11yBlock();
        checkBootGuardAndSafeMode();
        checkProbeOrder();
        System.out.println("PASS HomeStatusCheck");
    }

    private static void checkBootGuardAndSafeMode() {
        long t0 = 1_000_000L;
        BootGuardPolicy.Decision d1 = BootGuardPolicy.onMainProcessStart(null, CURRENT, t0);
        check(!d1.getEnterSafeMode() && d1.getNext().getFails() == 1, "start 1 failed");
        BootGuardPolicy.Decision d2 = BootGuardPolicy.onMainProcessStart(d1.getNext(), CURRENT, t0 + 5_000L);
        check(!d2.getEnterSafeMode() && d2.getNext().getFails() == 2, "start 2 failed");
        BootGuardPolicy.Decision d3 = BootGuardPolicy.onMainProcessStart(d2.getNext(), CURRENT, t0 + 10_000L);
        check(!d3.getEnterSafeMode() && d3.getNext().getFails() == 3, "start 3 failed");
        BootGuardPolicy.Decision d4 = BootGuardPolicy.onMainProcessStart(d3.getNext(), CURRENT, t0 + 15_000L);
        check(d4.getEnterSafeMode() && d4.getNext().getSafeMode(), "4th start within window must enter safe mode");
        check(BootGuardPolicy.isSubProcessSafeMode(d4.getNext(), CURRENT), "sub process should mirror safe mode");

        // Safe mode persists across window until user exits or upgrades
        BootGuardPolicy.Decision d5 = BootGuardPolicy.onMainProcessStart(d4.getNext(), CURRENT, t0 + 600_000L);
        check(d5.getEnterSafeMode() && d5.getNext().getSafeMode(), "safe mode must persist");

        // Encode / decode round-trip
        BootGuardPolicy.State decoded = BootGuardPolicy.decode(BootGuardPolicy.encode(d4.getNext()));
        check(decoded != null && decoded.equals(d4.getNext()), "boot guard codec mismatch");

        // Version upgrade clears safe mode
        BootGuardPolicy.Decision upgraded = BootGuardPolicy.onMainProcessStart(d4.getNext(), CURRENT + 1, t0 + 20_000L);
        check(!upgraded.getEnterSafeMode() && !upgraded.getNext().getSafeMode() && upgraded.getNext().getFails() == 1,
                "version upgrade must reset safe mode");

        // Exit safe mode resets counters
        BootGuardPolicy.State exited = BootGuardPolicy.onExitSafeMode(CURRENT, t0 + 30_000L);
        check(!exited.getSafeMode() && exited.getFails() == 0, "exit safe mode failed");

        // Healthy start resets fail counter; elapsed > 60s decays fail counter
        BootGuardPolicy.State healthy = BootGuardPolicy.onHealthy(d3.getNext(), CURRENT, t0 + 15_000L);
        check(healthy.getFails() == 0 && !healthy.getSafeMode(), "healthy must reset fails");
        BootGuardPolicy.Decision decayed = BootGuardPolicy.onMainProcessStart(d3.getNext(), CURRENT, t0 + 100_000L);
        check(!decayed.getEnterSafeMode() && decayed.getNext().getFails() == 1, "expired fails must decay");

        // HomeStatusPolicy safe mode decision
        Receipt safeReceipt = new Receipt(ReceiptKind.SUCCESS, "安全模式", CURRENT, ModuleRuntime.INTEGRATED, false, true);
        Decision hd = decide(PatchKind.LOCAL_INTEGRATED, true, safeReceipt);
        expect(hd, Action.COPY_CRASH_LOG, "防闪退安全模式", "复制崩溃日志", "退出安全模式重试");
        check(hd.getSafeMode() && hd.getConclusive(), "home safeMode flag missing: " + hd);
    }

    private static void checkOfficialA11yBlock() {
        check(!ConfigSpec.isOfficialA11yDoubao(100511012L, "1.5.11"), "1.5.11 should be allowed");
        check(!ConfigSpec.isOfficialA11yDoubao(100512010L, "1.5.12"), "1.5.12 should be allowed");
        check(!ConfigSpec.isOfficialA11yDoubao(100512999L, "1.5.12.9"), "1.5.12.9 should be allowed");
        check(ConfigSpec.isOfficialA11yDoubao(100513000L, "1.5.13"), "1.5.13 must be blocked");
        check(ConfigSpec.isOfficialA11yDoubao(10L, "1.5.13"), "versionName 1.5.13 must be blocked");
        check(ConfigSpec.isOfficialA11yDoubao(10L, "1.5.13.1"), "1.5.13.1 must be blocked");
        check(ConfigSpec.isOfficialA11yDoubao(10L, "1.5.13-beta1"), "1.5.13-beta1 must be blocked");
        check(ConfigSpec.isOfficialA11yDoubao(10L, "1.5.14"), "1.5.14 must be blocked");
        check(ConfigSpec.isOfficialA11yDoubao(10L, "1.6.0"), "1.6.0 must be blocked");
        check(ConfigSpec.isOfficialA11yDoubao(10L, "2.0"), "2.0 must be blocked");
        check(ConfigSpec.isOfficialA11yDoubao(100513012L, ""), "versionCode >= 100513000 must be blocked");
        check(!ConfigSpec.isSupportedDoubao(100513000L, "1.5.13"), "1.5.13 must not be marked supported");

        for (PatchKind kind : new PatchKind[]{
                PatchKind.ORIGINAL, PatchKind.MANAGER, PatchKind.LOCAL_INTEGRATED, PatchKind.EXTERNAL_INTEGRATED
        }) {
            DoubaoStatus blockedDisk = new DoubaoStatus(kind, 100513012L, "1.5.13", false, null,
                    Collections.emptyList(), -1, false, "apk-1513", kind == PatchKind.LOCAL_INTEGRATED, "");
            Decision d = HomeStatusPolicy.INSTANCE.decide(blockedDisk, NO_REPLY, true);
            expect(d, Action.COPY_QQ,
                    "当前安装的豆包输入法版本为：1.5.13",
                    "官方已经内置了无障碍，本模块无法使用",
                    "请安装小于1.5.13版本的豆包输入法",
                    "可前往本模块交流群下载",
                    "乐天的居家小屋 1135031490");
            check(d.getOfficialA11yBlocked() && d.getConclusive(), "official a11y block flag missing: " + d);

            PatchWizardPolicy.Decision wd = PatchWizardPolicy.decide(new PatchWizardPolicy.Input(
                    true, kind, false, true, true, true, false, true));
            check(wd.getStage() == PatchWizardPolicy.Stage.OFFICIAL_A11Y_BLOCKED, "wizard did not block 1.5.13: " + wd);
            check(wd.getShouldClearStalePrepared(), "wizard should clear stale prepared on 1.5.13");
        }
    }

    private static void checkProbeOrder() {
        StatusProbeQueue<String> queue = new StatusProbeQueue<>();
        long first = queue.begin();
        check(queue.receive(first, "first") != null, "first probe not started");
        long second = queue.begin();
        check(!queue.isCurrent(first), "new request failed to invalidate running snapshot");
        check(queue.receive(second, "second") == null, "concurrent probe started");
        long latest = queue.begin();
        check(queue.receive(second, "late") == null, "late receipt accepted");
        check(queue.receive(latest, "latest") == null, "latest should wait for worker");
        StatusProbeQueue.Request<String> next = queue.finish();
        check(next != null && next.getId() == latest && "latest".equals(next.getReceipt()), "wrong probe rerun");
        long waiting = queue.begin();
        check(queue.finish() == null && !queue.isCurrent(latest), "old snapshot used while waiting for receipt");
        check(queue.receive(waiting, "ready") != null, "worker did not restart after delayed receipt");
    }

    private static PatchWizardPolicy.Stage wizard(PatchKind kind, boolean matches, boolean stale, boolean prepared) {
        return PatchWizardPolicy.decide(new PatchWizardPolicy.Input(kind != PatchKind.UNKNOWN, kind, matches,
                prepared, prepared, true, stale)).getStage();
    }
}
