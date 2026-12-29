import io.github.doubaoa11y.hook.CandidateOriginState;
import io.github.doubaoa11y.hook.CandidatePages;
import io.github.doubaoa11y.hook.EchoTextChange;
import io.github.doubaoa11y.hook.GestureSpeechFormat;
import io.github.doubaoa11y.hook.InputPrivacy;
import io.github.doubaoa11y.hook.PhraseNavPolicy;
import io.github.doubaoa11y.hook.RapidMoveDetector;
import io.github.doubaoa11y.hook.SelectionDelta;
import io.github.doubaoa11y.hook.SelectionOverrideTiming;
import io.github.doubaoa11y.hook.SelectionSpeechGate;
import io.github.doubaoa11y.hook.ToolbarTooltipPolicy;
import io.github.doubaoa11y.hook.TwoFingerTapPolicy;
import io.github.doubaoa11y.hook.UndoVerifyPolicy;
import io.github.doubaoa11y.hook.VoiceEchoGate;
import io.github.doubaoa11y.hook.VoiceSendPolicy;
import io.github.doubaoa11y.hook.VoiceStartSoundGate;

/** 只测试内存中的真实策略类，不连接设备、不读写用户配置或输入。 */
public final class ReaderEchoCheck {
    private static int count;
    private static void check(boolean value) {
        if (!value) throw new AssertionError("reader echo check " + (count + 1));
        count++;
    }
    private static EchoTextChange.Change change(String before, String after) {
        return EchoTextChange.INSTANCE.between(before, after);
    }
    public static void main(String[] args) {
        check(change("相同", "相同").getInserted().isEmpty());
        check(change("相同", "相同").getRemoved().isEmpty());
        check("a".equals(change("", "a").getInserted()));
        check("a".equals(change("a", "aa").getInserted())); // 两次同字都是真实插入
        check("好".equals(change("你好", "你").getRemoved()));
        check("新".equals(change("旧文本", "新文本").getInserted()));
        check("旧".equals(change("旧文本", "新文本").getRemoved()));
        check("😀".equals(change("a😀b", "ab").getRemoved()));
        check("😁".equals(change("a😀b", "a😁b").getInserted()));
        check("😀".equals(change("a😀b", "a😁b").getRemoved()));
        check("😀".equals(change("😀", "😀😀").getInserted()));
        check("\n".equals(change("a\nb", "ab").getRemoved()));

        VoiceEchoGate voice = new VoiceEchoGate();
        long first = voice.begin();
        check(voice.accept(first));
        check(!voice.accept(first)); // 同一录音组字+commit不重复
        long second = voice.begin();
        check(!voice.accept(first));
        check(voice.accept(second)); // 下一录音说相同单字仍可读
        long cancelled = voice.begin();
        voice.cancel();
        check(!voice.accept(cancelled));

        CandidateOriginState s = new CandidateOriginState();
        check(!s.snapshot(false, true, true)); // 光标联想本身不是输入来源
        s.input(CandidateOriginState.Input.KEY);
        check(!s.snapshot(false, true, null)); // 无引擎证据不猜九键
        check(s.snapshot(false, true, true));
        check(s.isOpen());
        check(s.snapshot(false, true, true)); // 无墙钟过期
        s.committed();
        check(!s.isOpen());
        check(s.snapshot(false, true, true)); // 部分组字之后引擎仍在组字
        s.committed();
        check(s.awaitingAssociation());
        check(!s.snapshot(false, false, false));
        check(s.awaitingAssociation()); // 上屏后的空快照先到，仍可接收本会话联想
        check(s.snapshot(false, true, false));
        check(s.isAssociative());
        check(!s.isComposing());
        s.input(CandidateOriginState.Input.KEY);
        check(!s.isComposing()); // 新键按下，上一批联想不能抢占导航
        check(s.snapshot(true, true, true) && s.isComposing());
        s.committed();
        check(s.snapshot(false, true, false) && s.isAssociative());
        s.cursorMoved();
        check(!s.awaitingAssociation());
        check(!s.snapshot(false, true, false)); // 移光标后迟到的云端联想失效
        check(!s.snapshot(false, true, true)); // 完整提交后不复活旧来源
        s.input(CandidateOriginState.Input.HANDWRITING);
        check(s.snapshot(false, true, null));
        check(s.snapshot(false, true, false) && s.isComposing()); // 手写没有拼音，不等于引擎拼音模式
        s.cursorMoved();
        check(!s.snapshot(false, true, true));
        check(!s.snapshot(true, true, true)); // 移光标后旧快照不能抢回手势
        s.input(CandidateOriginState.Input.COMPOSING);
        check(!s.snapshot(false, true, null)); // 编辑器被动重框不能解除移光标隔离
        s.input(CandidateOriginState.Input.KEY);
        s.input(CandidateOriginState.Input.COMPOSING);
        check(s.snapshot(false, true, null));
        s.clear();
        check(!s.snapshot(false, true, true));
        check(s.snapshot(true, true, null)); // 原有明确拼音通路保留
        s.clear();
        s.input(CandidateOriginState.Input.HANDWRITING);
        check(!s.snapshot(false, false, null));
        check(s.snapshot(false, true, null)); // 先空后出识别结果仍属于同一笔
        // 手写识别后宿主写 setComposingText 时，必须保留 HANDWRITING 来源标记
        s.input(CandidateOriginState.Input.COMPOSING);
        check(s.fromHandwriting());
        check(s.snapshot(false, true, false) && s.isComposing());
        s.committed();
        check(s.awaitingAssociation());
        check(s.snapshot(false, true, false) && s.isAssociative());
        s.input(CandidateOriginState.Input.HANDWRITING);
        check(s.fromHandwriting());
        check(s.snapshot(false, true, false) && s.isComposing());
        s.clear();
        check(!s.snapshot(false, true, null));

        check(InputPrivacy.INSTANCE.isPassword(0x81));
        check(InputPrivacy.INSTANCE.isPassword(0x91));
        check(InputPrivacy.INSTANCE.isPassword(0xe1));
        check(InputPrivacy.INSTANCE.isPassword(0x12));
        check(!InputPrivacy.INSTANCE.isPassword(0x01));
        check(!InputPrivacy.INSTANCE.isPassword(0x02));

        // SelectionDelta：选区增量差分
        SelectionDelta.Result d1 = SelectionDelta.INSTANCE.between("你好世界", 4, 4, 4, 3);
        check(d1.getKind() == SelectionDelta.Kind.EXPANDED && "界".equals(d1.getText()));
        SelectionDelta.Result d2 = SelectionDelta.INSTANCE.between("你好世界", 4, 3, 4, 2); // 反向传参
        check(d2.getKind() == SelectionDelta.Kind.EXPANDED && "世".equals(d2.getText()));
        SelectionDelta.Result d2Norm = SelectionDelta.INSTANCE.between("你好世界", 3, 4, 2, 4); // 规范化传参
        check(d2Norm.getKind() == SelectionDelta.Kind.EXPANDED && "世".equals(d2Norm.getText()));
        SelectionDelta.Result d3 = SelectionDelta.INSTANCE.between("你好世界", 2, 4, 3, 4); // 缩回一字
        check(d3.getKind() == SelectionDelta.Kind.SHRUNK && "世".equals(d3.getText()));
        SelectionDelta.Result d4 = SelectionDelta.INSTANCE.between("你好世界", 3, 4, 4, 4); // 缩回起点
        check(d4.getKind() == SelectionDelta.Kind.CLEARED && d4.getText().isEmpty());
        SelectionDelta.Result d5 = SelectionDelta.INSTANCE.between("你好世界", 0, 0, 0, 1); // 向右扩选
        check(d5.getKind() == SelectionDelta.Kind.EXPANDED && "你".equals(d5.getText()));
        SelectionDelta.Result d6 = SelectionDelta.INSTANCE.between("你好世界", 0, 1, 0, 2);
        check(d6.getKind() == SelectionDelta.Kind.EXPANDED && "好".equals(d6.getText()));
        SelectionDelta.Result d7 = SelectionDelta.INSTANCE.between("你好世界", 0, 4, 0, 3); // 全选后左滑缩回
        check(d7.getKind() == SelectionDelta.Kind.SHRUNK && "界".equals(d7.getText()));
        SelectionDelta.Result d8 = SelectionDelta.INSTANCE.between("你好世界", 2, 3, 0, 2); // 跨锚点反转
        check(d8.getKind() == SelectionDelta.Kind.EXPANDED && "你好".equals(d8.getText()));
        SelectionDelta.Result d9 = SelectionDelta.INSTANCE.between("a😀b", 3, 4, 1, 4); // Emoji 代理对
        check(d9.getKind() == SelectionDelta.Kind.EXPANDED && "😀".equals(d9.getText()));
        SelectionDelta.Result dSame = SelectionDelta.INSTANCE.between("你好世界", 1, 3, 1, 3);
        check(dSame.getKind() == SelectionDelta.Kind.NONE);
        SelectionDelta.Result dClamp = SelectionDelta.INSTANCE.between("ab", -5, 10, 0, 10);
        check(dClamp.getKind() == SelectionDelta.Kind.NONE);

        // SelectionSpeechGate：一次性限时防重
        SelectionSpeechGate gate = new SelectionSpeechGate();
        check(!gate.consumeSkipNext(1000L));
        gate.markSkipNext(1000L, 500L);
        check(gate.consumeSkipNext(1200L));
        check(!gate.consumeSkipNext(1201L)); // 消费一次即清除
        gate.markSkipNext(2000L, 500L);
        check(!gate.consumeSkipNext(2500L)); // 过期自动失效
        gate.markSkipNext(3000L, 500L);
        gate.reset();
        check(!gate.consumeSkipNext(3100L));

        // SelectionOverrideTiming：方案 A 下的对齐缓冲
        check(SelectionOverrideTiming.INSTANCE.selectionDelayMs("com.nirenr.talkman") == 30L);
        check(SelectionOverrideTiming.INSTANCE.selectionDelayMs("com.bjbyhd.voiceback") == 30L);
        check(SelectionOverrideTiming.INSTANCE.cancelSelectionDelayMs("com.nirenr.talkman") >= 130L);
        check(SelectionOverrideTiming.INSTANCE.cancelSelectionDelayMs("") >= 130L);
        check(SelectionOverrideTiming.INSTANCE.cancelSelectionDelayMs("com.bjbyhd.voiceback") == 45L);
        check(SelectionOverrideTiming.INSTANCE.textChangeDelayMs("com.nirenr.talkman") == 55L);
        check(SelectionOverrideTiming.INSTANCE.fallbackMs(30L) > 30L);

        // GestureSpeechFormat：先念文字/字数，再念“已xx”
        check("界已选中".equals(GestureSpeechFormat.INSTANCE.selected("界")));
        check("界已取消".equals(GestureSpeechFormat.INSTANCE.deselected("界")));
        check("好已删除".equals(GestureSpeechFormat.INSTANCE.deleted("好", 1)));
        check("逗号已删除".equals(GestureSpeechFormat.INSTANCE.deleted("逗号", 1)));
        check("一二三四五六七八已删除".equals(GestureSpeechFormat.INSTANCE.deleted("一二三四五六七八", 8)));
        check("8个字已删除".equals(GestureSpeechFormat.INSTANCE.deleted("", 8)));
        check("你好已复制".equals(GestureSpeechFormat.INSTANCE.copied("你好", 2)));
        check("你好已剪切".equals(GestureSpeechFormat.INSTANCE.cut("你好", 2)));
        check("你好已粘贴".equals(GestureSpeechFormat.INSTANCE.pasted("你好", 2)));
        check("你好已上屏".equals(GestureSpeechFormat.INSTANCE.committed("你好", 2)));
        check("已上屏".equals(GestureSpeechFormat.INSTANCE.committed("", 0)));
        check("编辑框已清空".equals(GestureSpeechFormat.INSTANCE.cleared()));
        check("空格".equals(GestureSpeechFormat.INSTANCE.formatRemoved(" ", ch -> ch)));
        check("换行".equals(GestureSpeechFormat.INSTANCE.formatRemoved("\n", ch -> ch)));
        check("3个空格".equals(GestureSpeechFormat.INSTANCE.formatRemoved("   ", ch -> ch)));
        check("2个换行".equals(GestureSpeechFormat.INSTANCE.formatRemoved("\r\n\n", ch -> ch)));
        check("逗号".equals(GestureSpeechFormat.INSTANCE.formatRemoved(",", ch -> ",".equals(ch) ? "逗号" : ch)));
        check("第一行换行第二行".equals(GestureSpeechFormat.INSTANCE.formatRemoved("第一行\r\n第二行", ch -> ch)));

        // EchoTextChange.shouldEchoEmptyCommit：豆包按删除键删选区走 commitText("", 1)
        check(EchoTextChange.INSTANCE.shouldEchoEmptyCommit(true, false, false, "选中文本", ""));
        check(EchoTextChange.INSTANCE.shouldEchoEmptyCommit(true, true, true, "选中文本", ""));
        check(EchoTextChange.INSTANCE.shouldEchoEmptyCommit(false, false, false, "选中文本", ""));
        check(!EchoTextChange.INSTANCE.shouldEchoEmptyCommit(false, true, false, "ni", "")); // 清除组字不误报删除
        check(!EchoTextChange.INSTANCE.shouldEchoEmptyCommit(false, false, true, "ni", "")); // 引擎组字态不误报删除
        check(!EchoTextChange.INSTANCE.shouldEchoEmptyCommit(false, false, false, "", ""));
        check(!EchoTextChange.INSTANCE.shouldEchoEmptyCommit(false, false, false, "旧", "新"));

        // PhraseNavPolicy：常用语 owner 提取、边界步进与播报格式
        check("/data/user/0/pkg/files/.dict/user/uid1".equals(
                PhraseNavPolicy.INSTANCE.extractOwnerArg(new Object[]{"a", "b", "c", "/data/user/0/pkg/files/.dict/user/uid1/"})));
        check("/data/user/0/pkg/files/.dict/user".equals(
                PhraseNavPolicy.INSTANCE.extractOwnerArg(new Object[]{"x", "/data/user/0/pkg/files/.dict/user/"})));
        check(PhraseNavPolicy.INSTANCE.extractOwnerArg(new Object[]{"a", "b", "c"}) == null);
        check(PhraseNavPolicy.INSTANCE.computeStep(0, false, -1, 1) == null);
        PhraseNavPolicy.StepOutcome ps0 = PhraseNavPolicy.INSTANCE.computeStep(3, false, -1, 1);
        check(ps0 != null && ps0.getIndex() == 0 && !ps0.getHitBoundary() && ps0.getBoundaryKind() == PhraseNavPolicy.BOUNDARY_NONE);
        PhraseNavPolicy.StepOutcome ps1 = PhraseNavPolicy.INSTANCE.computeStep(3, true, 0, -1);
        check(ps1 != null && ps1.getIndex() == 0 && ps1.getHitBoundary() && ps1.getBoundaryKind() == PhraseNavPolicy.BOUNDARY_FIRST);
        PhraseNavPolicy.StepOutcome ps2 = PhraseNavPolicy.INSTANCE.computeStep(3, true, 0, 1);
        check(ps2 != null && ps2.getIndex() == 1 && !ps2.getHitBoundary());
        PhraseNavPolicy.StepOutcome ps3 = PhraseNavPolicy.INSTANCE.computeStep(3, true, 2, 1);
        check(ps3 != null && ps3.getIndex() == 2 && ps3.getHitBoundary() && ps3.getBoundaryKind() == PhraseNavPolicy.BOUNDARY_LAST);
        check("1. 你好，世界".equals(PhraseNavPolicy.INSTANCE.formatItem(0, "  你好\r\n世界  ")));
        check("2. 空白".equals(PhraseNavPolicy.INSTANCE.formatItem(1, "   ")));
        check("你好，世界".equals(PhraseNavPolicy.INSTANCE.formatCommitLabel("你好\n世界")));

        // RapidMoveDetector：正常逐字滑动不抢麦，极速连滑（<=150ms）才补念最后一格
        RapidMoveDetector rapid = new RapidMoveDetector(150L);
        check(!rapid.record(1000L, "你"));
        check(!rapid.record(1250L, "好")); // 250ms 正常节奏
        check(!rapid.record(1550L, "世")); // 300ms 正常节奏，连续 3 格也不抢麦
        check(!rapid.record(1800L, "界")); // 250ms 正常节奏
        check(rapid.consumePending().getFirst() == 0);
        check(!rapid.record(2000L, "一"));
        check(rapid.record(2100L, "二"));  // 100ms 极速连滑：落入读屏去抖窗口
        check(rapid.record(2210L, "三"));  // 110ms 极速连滑
        kotlin.Pair<Integer, String> pending = rapid.consumePending();
        check(pending.getFirst() == 3 && "三".equals(pending.getSecond()));
        check(rapid.consumePending().getFirst() == 0); // 消费即清空

        // CandidatePages：分页追加、累计全量、滑动窗口均保留上一页以便向左翻回
        java.util.List<String> mixed = java.util.Arrays.asList("你好", "a", "😀", "𠀀", "词组", "〇", "〇");
        check(CandidatePages.INSTANCE.nextSingle(mixed, -1, 1) == 3);
        check(CandidatePages.INSTANCE.nextSingle(mixed, 3, 1) == 5);
        check(CandidatePages.INSTANCE.nextSingle(mixed, 5, 1) == 6);
        check(CandidatePages.INSTANCE.nextSingle(mixed, 5, -1) == 3);
        check(CandidatePages.INSTANCE.nextSingle(mixed, 3, -1) == -1);
        check(CandidatePages.INSTANCE.nextSingle(mixed, 6, 1) == -1);
        check(CandidatePages.INSTANCE.nextSingle(mixed.subList(0, 3), -1, 1) == -1);

        CandidatePages.Merged p1 = CandidatePages.INSTANCE.merge(
                java.util.Arrays.asList("你", "泥"),
                java.util.Arrays.asList(0, 1),
                java.util.Arrays.asList("拟", "逆"),
                java.util.Arrays.asList(2, 3),
                true);
        check(p1.getFirstNew() == 2);
        check(p1.getItems().equals(java.util.Arrays.asList("你", "泥", "拟", "逆")));
        check(p1.getEngineIdx().equals(java.util.Arrays.asList(0, 1, 2, 3)));

        CandidatePages.Merged p2 = CandidatePages.INSTANCE.merge(
                java.util.Arrays.asList("你", "泥"),
                java.util.Arrays.asList(0, 1),
                java.util.Arrays.asList("你", "泥", "拟", "逆"),
                java.util.Arrays.asList(0, 1, 2, 3),
                true);
        check(p2.getFirstNew() == 2 && p2.getItems().size() == 4);

        CandidatePages.Merged p3 = CandidatePages.INSTANCE.merge(
                java.util.Arrays.asList("你", "泥", "拟"),
                java.util.Arrays.asList(0, 1, 2),
                java.util.Arrays.asList("拟", "逆", "妮"),
                java.util.Arrays.asList(2, 3, 4),
                true);
        check(p3.getFirstNew() == 3);
        check(p3.getItems().equals(java.util.Arrays.asList("你", "泥", "拟", "逆", "妮")));
        check(p3.getEngineIdx().equals(java.util.Arrays.asList(0, 1, 2, 3, 4)));

        CandidatePages.Merged p4 = CandidatePages.INSTANCE.merge(
                java.util.Arrays.asList("你", "泥"),
                java.util.Arrays.asList(0, 1),
                java.util.Arrays.asList("你", "泥"),
                java.util.Arrays.asList(0, 1),
                true);
        check(p4.getFirstNew() == -1 && p4.getItems().size() == 2);

        // TwoFingerTapPolicy：双指双击空中间隔与滑/拖互斥策略
        check(TwoFingerTapPolicy.INSTANCE.doubleGapMs(0) == 440L);
        check(TwoFingerTapPolicy.INSTANCE.doubleGapMs(1) == 380L);
        check(TwoFingerTapPolicy.INSTANCE.doubleGapMs(2) == 340L);
        // 第 1 拍抬手到第 2 拍按下 280ms，中心点偏移 50px（容差 240px）：命中双指双击
        check(TwoFingerTapPolicy.INSTANCE.isDoubleTap(true, 1000L, 1280L, 50f, -40f, 240f, 340L));
        // 超过空中间隔或位移超容差或未挂起：拒绝
        check(!TwoFingerTapPolicy.INSTANCE.isDoubleTap(true, 1000L, 1380L, 10f, 10f, 240f, 340L));
        check(!TwoFingerTapPolicy.INSTANCE.isDoubleTap(true, 1000L, 1200L, 260f, 10f, 240f, 340L));
        check(!TwoFingerTapPolicy.INSTANCE.isDoubleTap(false, 1000L, 1200L, 10f, 10f, 240f, 340L));
        // 拖动开启且当前方向绑定了拖动动作：先挂起普通滑动，避免先触发滑动再触发拖动
        check(TwoFingerTapPolicy.INSTANCE.shouldDeferSlideForDrag(true, 41));
        check(!TwoFingerTapPolicy.INSTANCE.shouldDeferSlideForDrag(true, 0));
        check(!TwoFingerTapPolicy.INSTANCE.shouldDeferSlideForDrag(false, 41));
        check(!TwoFingerTapPolicy.INSTANCE.shouldDeferSlideForDrag(false, 0));
        check(TwoFingerTapPolicy.INSTANCE.isDoubleTap(true, 1000L, 1340L, 240f, -240f, 240f, 340L));
        check(!TwoFingerTapPolicy.INSTANCE.isDoubleTap(true, 1000L, 999L, 0f, 0f, 240f, 340L));

        // ToolbarTooltipPolicy & VoiceSendPolicy：「说完即发」开关文案与提示条分类
        check("说完即发，已开启".equals(VoiceSendPolicy.INSTANCE.buttonLabel(Boolean.TRUE)));
        check("说完即发，已关闭".equals(VoiceSendPolicy.INSTANCE.buttonLabel(Boolean.FALSE)));
        check("说完即发".equals(VoiceSendPolicy.INSTANCE.buttonLabel(null)));
        check(!ToolbarTooltipPolicy.INSTANCE.isVoiceTooltipSource("VOICE_SEND_MODE"));
        check(!ToolbarTooltipPolicy.INSTANCE.isVoiceTooltipSource("voice_send_mode"));
        check(!ToolbarTooltipPolicy.INSTANCE.isVoiceTooltipSource(""));
        check(ToolbarTooltipPolicy.INSTANCE.isVoiceTooltipSource("ASR_HEADSET_MIC_GUIDE"));
        check(ToolbarTooltipPolicy.INSTANCE.isVoiceTooltipSource("VOICE_INPUT_TIP"));
        check(ToolbarTooltipPolicy.INSTANCE.isVoiceTooltipSource("SPEECH_GUIDE"));

        // UndoVerifyPolicy：防超长截断/空快照误补发双重 Ctrl+Z，防不可读失败误报已撤销
        check(UndoVerifyPolicy.INSTANCE.shouldFallbackCtrlZ(true, true, true, true, false));
        check(!UndoVerifyPolicy.INSTANCE.shouldFallbackCtrlZ(true, true, false, true, false)); // 截断快照禁止二次 Ctrl+Z
        check(!UndoVerifyPolicy.INSTANCE.shouldFallbackCtrlZ(true, true, true, false, false)); // after==null 禁止二次 Ctrl+Z
        check(!UndoVerifyPolicy.INSTANCE.shouldFallbackCtrlZ(true, true, true, true, true));   // 已变化不补发
        check(!UndoVerifyPolicy.INSTANCE.shouldFallbackCtrlZ(false, true, true, true, false)); // ctxOk==false 已发过一次
        check(UndoVerifyPolicy.INSTANCE.decide(true, false, true, true, true, true) == UndoVerifyPolicy.Outcome.UNDONE);
        check(UndoVerifyPolicy.INSTANCE.decide(true, true, true, true, true, false) == UndoVerifyPolicy.Outcome.NO_EFFECT);
        check(UndoVerifyPolicy.INSTANCE.decide(false, true, true, true, true, false) == UndoVerifyPolicy.Outcome.UNSUPPORTED);
        check(UndoVerifyPolicy.INSTANCE.decide(false, false, false, false, false, false) == UndoVerifyPolicy.Outcome.UNSUPPORTED);
        check(UndoVerifyPolicy.INSTANCE.decide(false, true, false, false, false, false) == UndoVerifyPolicy.Outcome.UNDONE);
        check(UndoVerifyPolicy.INSTANCE.decide(true, false, true, false, true, false) == UndoVerifyPolicy.Outcome.UNDONE);

        // VoiceStartSoundGate：100ms 预录音挂起提示音、真正进 ASR 再播，取消时不产生幽灵提示音
        VoiceStartSoundGate sg = new VoiceStartSoundGate();
        check(sg.onRecordStart(1000L)); // 直接点麦克风：立即播音
        check(!sg.onSpaceAsrEntered(true)); // 已播过不重复播
        sg.onStopOrDiscard();
        sg.notePreRecord(2000L, 450L);
        check(!sg.onRecordStart(2020L)); // 100ms 预录音阶段：先不播音
        check(sg.onSpaceAsrEntered(true)); // 175ms 真正进 ASR：补播一次
        check(!sg.onSpaceAsrEntered(true)); // 不重复播
        sg.onStopOrDiscard();
        sg.notePreRecord(3000L, 450L);
        check(!sg.onRecordStart(3020L)); // 预录音挂起
        sg.onStopOrDiscard();            // 中途取消
        check(!sg.onSpaceAsrEntered(false)); // 绝不产生幽灵提示音
        // 慢设备：StartAsrOnSpaceLPress 先到，AudioRecord 后完成启动
        sg.notePreRecord(4000L, 450L);
        check(!sg.onSpaceAsrEntered(false)); // 尚未录到时不提前播
        check(sg.onRecordStart(4090L));      // 录音启动即播一次

        System.out.println("PASS " + count + " reader echo/candidate policy checks; no device or user data accessed");
    }
}
