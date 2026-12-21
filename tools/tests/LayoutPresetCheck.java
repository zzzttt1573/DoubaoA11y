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
        // 穷举五项各自为符合推荐、不符合推荐、未知时的全部 243 种回执：
        // 只要至少有一项已知且不符合推荐配置即弹窗。
        for (int combination = 0; combination < 243; combination++) {
            int digits = combination;
            int known = 0;
            int mismatch = 0;
            for (LayoutItem item : LayoutItem.values()) {
                int state = digits % 3;
                if (state != 2) known |= item.getBit();
                if (state == 1) mismatch |= item.getBit();
                digits /= 3;
            }
            boolean expected = known != 0 && mismatch != 0;
            expect(POLICY.mayOffer(known, mismatch, true, true, false, false, false) == expected,
                    "五项状态组合 " + combination + " known=" + known + " mismatch=" + mismatch);
        }
        expect(!POLICY.mayOffer(ALL, ALL, false, true, false, false, false), "无有效连接或版本不符");
        expect(!POLICY.mayOffer(ALL, ALL, true, false, false, false, false), "须知尚未同意");
        expect(!POLICY.mayOffer(ALL, ALL, true, true, true, false, false), "升级或修复弹窗打开");
        expect(!POLICY.mayOffer(ALL, ALL, true, true, false, false, true), "本次首页已提示");
        expect(POLICY.mayOffer(ALL, LayoutItem.ENTER.getBit(), true, true, false, false, false), "仅一项不符合时弹窗");
        expect(!POLICY.mayOffer(ALL, 0, true, true, false, false, false), "全部符合推荐时不弹窗");
        expect(!POLICY.mayOffer(ALL, LayoutItem.ENTER.getBit(), true, true, false, true, false), "已勾不再提示后不弹窗");
        expect(!POLICY.mayOffer(-1, ALL, true, true, false, false, false), "缺失已知状态字段");
        expect(!POLICY.mayOffer(ALL, -1, true, true, false, false, false), "缺失不符状态字段");
        expect(!POLICY.mayOffer(LayoutItem.TOOLBAR.getBit(), LayoutItem.ENTER.getBit(), true, true, false, false, false), "不符位不在已知位集合内");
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
