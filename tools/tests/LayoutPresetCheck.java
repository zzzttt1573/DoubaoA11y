import io.github.doubaoa11y.LayoutItem;
import io.github.doubaoa11y.LayoutPreset;
import io.github.doubaoa11y.LayoutPresetSession;

class LayoutPresetCheck {
    private static final LayoutPreset POLICY = LayoutPreset.INSTANCE;
    private static final int ALL = LayoutPreset.ALL;

    private static void expect(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        // 穷举五项各自为默认、非默认、未知时的全部 243 种回执。
        for (int combination = 0; combination < 243; combination++) {
            int digits = combination;
            int known = 0;
            int defaults = 0;
            for (LayoutItem item : LayoutItem.values()) {
                int state = digits % 3;
                if (state != 2) known |= item.getBit();
                if (state == 0) defaults |= item.getBit();
                digits /= 3;
            }
            expect(POLICY.mayOffer(known, defaults, true, true, false, false, false) == (combination == 0),
                    "五项状态组合 " + combination);
        }
        expect(!POLICY.mayOffer(ALL, ALL, false, true, false, false, false), "无有效连接或版本不符");
        expect(!POLICY.mayOffer(ALL, ALL, true, false, false, false, false), "须知尚未同意");
        expect(!POLICY.mayOffer(ALL, ALL, true, true, true, false, false), "升级或修复弹窗打开");
        expect(!POLICY.mayOffer(ALL, ALL, true, true, false, false, true), "本次首页已提示");
        expect(POLICY.mayOffer(ALL, ALL, true, true, false, false, false), "暂不更改后重新打开");
        expect(!POLICY.mayOffer(ALL, ALL, true, true, false, true, false), "已勾不再提示后重新打开");
        expect(!POLICY.mayOffer(-1, ALL, true, true, false, false, false), "缺失已知状态字段");
        LayoutPresetSession session = new LayoutPresetSession();
        session.startPage();
        session.markShown();
        session.startPage();
        session.stopPage(false);
        expect(session.getShown(), "进入子页后仍为同一会话");
        session.stopPage(true);
        session.startPage();
        expect(session.getShown(), "旋转后仍为同一会话");
        session.stopPage(false);
        session.startPage();
        expect(!session.getShown(), "从后台重新打开后重新检查");
        System.out.println("LayoutPresetCheck passed (243 combinations and home/session gates)");
    }
}
