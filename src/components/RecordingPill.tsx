import { memo, useEffect, useState } from "react";
import type { AudioRecorderMeterSnapshot } from "../features/media/useAudioRecorder";

interface RecordingPillProps {
  visible: boolean;
  subscribeMeter: (listener: (snapshot: AudioRecorderMeterSnapshot) => void) => () => void;
  /** 当前录音场景提示："quick_new" 表示主页原地速记新笔记，"append_note" 表示插入当前笔记 */
  mode: "quick_new" | "append_note";
  isMobile?: boolean;
  onCancel: () => void;
  onFinish: () => void;
}

const DEFAULT_LEVELS = Array.from({ length: 12 }, () => 0.18);

function formatTimer(ms: number): string {
  const totalSec = Math.floor(Math.max(0, ms) / 1000);
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  return `${String(mins).padStart(2, "0")}:${String(secs).padStart(2, "0")}`;
}

/**
 * 素记 v3.0.0 全局「液态玻璃录音灵动条」（极简两键方案）：
 * - 左侧：呼吸朱砂红点 + 12 柱实时麦克风声波 + 等宽计时器；
 * - 右侧：[ ✕ 取消 ]（>3s 二次轻点防误触）+ [ ■ 完成 ]（竹青主按钮）。
 */
export const RecordingPill = memo(function RecordingPill({
  visible,
  subscribeMeter,
  mode,
  isMobile = false,
  onCancel,
  onFinish,
}: RecordingPillProps) {
  const [confirmDiscard, setConfirmDiscard] = useState(false);
  const [meter, setMeter] = useState<AudioRecorderMeterSnapshot>({
    elapsedMs: 0,
    levels: DEFAULT_LEVELS,
  });

  useEffect(() => {
    if (!visible) {
      setConfirmDiscard(false);
      setMeter({ elapsedMs: 0, levels: DEFAULT_LEVELS });
      return;
    }
    return subscribeMeter((next) => {
      setMeter(next);
    });
  }, [subscribeMeter, visible]);

  useEffect(() => {
    if (!confirmDiscard) return;
    const timer = window.setTimeout(() => setConfirmDiscard(false), 3000);
    return () => window.clearTimeout(timer);
  }, [confirmDiscard]);

  if (!visible) return null;

  const { elapsedMs, levels } = meter;

  const handleCancelClick = () => {
    if (elapsedMs >= 3000 && !confirmDiscard) {
      setConfirmDiscard(true);
      return;
    }
    setConfirmDiscard(false);
    onCancel();
  };

  return (
    <div
      role="status"
      aria-live="polite"
      className="fixed inset-x-0 z-[92] flex justify-center px-3.5 pointer-events-none"
      style={{
        bottom: isMobile ? "calc(var(--floral-safe-bottom, 0px) + 18px)" : "24px",
      }}
    >
      <div className="floral-glass-pill pointer-events-auto w-full max-w-[430px] rounded-[24px] px-3.5 py-2.5 flex items-center justify-between gap-2.5 shadow-[0_14px_38px_rgba(24,42,30,0.20)] border border-bamboo/22 animate-in fade-in slide-in-from-bottom-3 duration-200">
        {/* 左侧：呼吸红点 + 声波 + 实时计时 */}
        <div className="flex items-center gap-2.5 min-w-0">
          <span className="relative flex h-2.5 w-2.5 shrink-0" aria-hidden="true">
            <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-red-500 opacity-65" />
            <span className="relative inline-flex rounded-full h-2.5 w-2.5 bg-red-600" />
          </span>

          {/* 12 柱实时声波 */}
          <div className="flex items-center gap-[2.5px] h-5 shrink-0" aria-hidden="true">
            {levels.map((lv, idx) => (
              <span
                key={idx}
                className="w-[2.5px] rounded-full bg-bamboo/80 transition-[height] duration-75"
                style={{
                  height: `${Math.max(4, Math.min(20, Math.round(lv * 20)))}px`,
                }}
              />
            ))}
          </div>

          <div className="flex flex-col leading-tight min-w-0">
            <span className="font-mono text-[13.5px] font-semibold tabular-nums text-red-600 dark:text-red-400">
              {formatTimer(elapsedMs)}
            </span>
            <span className="text-[10px] text-ink-faint truncate">
              {mode === "quick_new" ? "语音随记" : "插入当前笔记"}
            </span>
          </div>
        </div>

        {/* 右侧：极简两键 [ ✕ 取消 ] + [ ■ 完成 ] */}
        <div className="flex items-center gap-1.5 shrink-0">
          <button
            type="button"
            onClick={handleCancelClick}
            className={`h-9 px-3 rounded-full text-[12px] font-medium transition-all active:scale-95 cursor-pointer whitespace-nowrap ${
              confirmDiscard
                ? "bg-red-500/15 text-red-600 dark:text-red-400 border border-red-500/35"
                : "bg-paper-deep/45 text-ink-soft hover:bg-paper-deep/70"
            }`}
            title={confirmDiscard ? "再次点击确认放弃录音" : "放弃本次录音"}
          >
            {confirmDiscard ? "确认放弃" : "取消"}
          </button>
          <button
            type="button"
            onClick={onFinish}
            className="h-9 px-3.5 rounded-full bg-bamboo text-cloud text-[12px] font-medium flex items-center gap-1.5 shadow-[0_4px_12px_rgba(45,90,61,0.26)] hover:bg-bamboo-light active:scale-95 transition-all cursor-pointer whitespace-nowrap"
            title="结束录音并保存"
          >
            <span className="w-2.5 h-2.5 rounded-[2.5px] bg-cloud shrink-0" aria-hidden="true" />
            <span>完成</span>
          </button>
        </div>
      </div>
    </div>
  );
});
