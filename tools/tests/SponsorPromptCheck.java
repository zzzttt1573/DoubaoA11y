import io.github.doubaoa11y.ModuleOpenSession;
import io.github.doubaoa11y.SponsorPromptPolicy;

class SponsorPromptCheck {
    private static final SponsorPromptPolicy POLICY = SponsorPromptPolicy.INSTANCE;

    private static void expect(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static SponsorPromptPolicy.Gates okGates() {
        return new SponsorPromptPolicy.Gates(true, true, false, false, false);
    }

    public static void main(String[] args) {
        // 1. 活跃天数里程碑：3、7、15、30 天
        expect(POLICY.decide(new SponsorPromptPolicy.State(2, 1, 0, 0), okGates()) == null, "2 天不提示");
        SponsorPromptPolicy.Prompt d3 = POLICY.decide(new SponsorPromptPolicy.State(3, 1, 0, 0), okGates());
        expect(d3 != null && d3.getDayMilestone() == 3 && d3.getOpenMilestone() == 0 && d3.getNextPromptedDay() == 3, "3 天触发");
        expect(POLICY.decide(new SponsorPromptPolicy.State(6, 5, 3, 0), okGates()) == null, "6 天不重复提示");
        SponsorPromptPolicy.Prompt d7 = POLICY.decide(new SponsorPromptPolicy.State(7, 5, 3, 0), okGates());
        expect(d7 != null && d7.getDayMilestone() == 7 && d7.getNextPromptedDay() == 7, "7 天触发");
        SponsorPromptPolicy.Prompt d15 = POLICY.decide(new SponsorPromptPolicy.State(15, 5, 7, 0), okGates());
        expect(d15 != null && d15.getDayMilestone() == 15 && d15.getNextPromptedDay() == 15, "15 天触发");
        SponsorPromptPolicy.Prompt d30 = POLICY.decide(new SponsorPromptPolicy.State(30, 5, 15, 0), okGates());
        expect(d30 != null && d30.getDayMilestone() == 30 && d30.getNextPromptedDay() == 30, "30 天触发");
        expect(POLICY.decide(new SponsorPromptPolicy.State(60, 5, 30, 0), okGates()) == null, "超过 30 天后不再按天数提示");

        // 2. 打开次数里程碑：10、50、100、150、200 次
        expect(POLICY.decide(new SponsorPromptPolicy.State(1, 9, 0, 0), okGates()) == null, "9 次不提示");
        int[] opens = new int[] {10, 50, 100, 150, 200};
        int prevOpen = 0;
        for (int target : opens) {
            SponsorPromptPolicy.Prompt p = POLICY.decide(new SponsorPromptPolicy.State(1, target, 0, prevOpen), okGates());
            expect(p != null && p.getOpenMilestone() == target && p.getDayMilestone() == 0 && p.getNextPromptedOpen() == target,
                    "打开 " + target + " 次应触发");
            prevOpen = target;
            expect(POLICY.decide(new SponsorPromptPolicy.State(1, target + 1, 0, prevOpen), okGates()) == null,
                    "打开 " + (target + 1) + " 次不重复触发");
        }
        expect(POLICY.decide(new SponsorPromptPolicy.State(1, 300, 0, 200), okGates()) == null, "超过 200 次后不再按次数提示");

        // 3. 同时跨越多档或同时满足天数与次数：只合并弹一次，并推进到最高档
        SponsorPromptPolicy.Prompt both = POLICY.decide(new SponsorPromptPolicy.State(18, 120, 0, 0), okGates());
        expect(both != null && both.getDayMilestone() == 15 && both.getOpenMilestone() == 100
                && both.getNextPromptedDay() == 15 && both.getNextPromptedOpen() == 100, "跨档合并一次弹窗");
        expect(both.message().contains("18 天") && both.message().contains("120 次"), "文案包含真实天数和次数");

        // 4. 门控检查：异常/未同意/忙碌/不再提示/本会话已弹
        SponsorPromptPolicy.State due = new SponsorPromptPolicy.State(3, 10, 0, 0);
        expect(POLICY.decide(due, new SponsorPromptPolicy.Gates(false, true, false, false, false)) == null, "非正常首页不弹");
        expect(POLICY.decide(due, new SponsorPromptPolicy.Gates(true, false, false, false, false)) == null, "未同意须知不弹");
        expect(POLICY.decide(due, new SponsorPromptPolicy.Gates(true, true, true, false, false)) == null, "有其他弹窗或忙碌时不弹");
        expect(POLICY.decide(due, new SponsorPromptPolicy.Gates(true, true, false, true, false)) == null, "勾选不再提示后永不弹");
        expect(POLICY.decide(due, new SponsorPromptPolicy.Gates(true, true, false, false, true)) == null, "本会话已弹不再弹");

        // 5. 日期合并：去重、忽略非法字符串、豆包重装后不倒退
        SponsorPromptPolicy.MergeResult m1 = POLICY.mergeDates("", 0, "20261221,20261221,invalid,20261222");
        expect("20261221,20261222".equals(m1.getCsv()) && m1.getTotalDays() == 2, "合并去重与过滤");
        SponsorPromptPolicy.MergeResult m2 = POLICY.mergeDates(m1.getCsv(), m1.getTotalDays(), "20261222,20261223");
        expect("20261221,20261222,20261223".equals(m2.getCsv()) && m2.getTotalDays() == 3, "增量累加不重复");
        SponsorPromptPolicy.MergeResult m3 = POLICY.mergeDates(m2.getCsv(), m2.getTotalDays(), "");
        expect(m3.getTotalDays() == 3, "宿主清空后总天数不倒退");

        // 6. 前台打开会话：子页切换与旋转不重复计数，退到后台再回来才算新一次打开
        ModuleOpenSession session = new ModuleOpenSession();
        expect(session.startPage(), "冷启动算打开 1 次");
        expect(!session.startPage(), "进入子页不重复计数");
        session.stopPage(false); // 首页 stop，子页仍在前台
        expect(!session.startPage(), "返回首页不重复计数");
        session.stopPage(false); // 子页 stop，首页仍在前台
        session.stopPage(true);  // 旋转屏幕
        expect(!session.startPage(), "旋转重建不重复计数");
        session.markSponsorPromptShown();
        expect(session.getSponsorPromptShown(), "标记本会话已提示");
        session.stopPage(false); // 退出到后台
        expect(!session.getSponsorPromptShown(), "退出后台后重置会话标记");
        expect(session.startPage(), "从后台重新打开算新一次");

        System.out.println("PASS SponsorPromptCheck (milestones, gates, date merge, open session)");
    }
}
