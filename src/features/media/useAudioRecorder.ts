import { useCallback, useEffect, useRef, useState } from "react";
import { pickRecordingFormat } from "./audio";
import { patchWebmDuration } from "./webmDuration";

export interface RecordedAudio {
  bytes: Uint8Array;
  extension: string;
  durationMs: number;
}

const WAVE_BAR_COUNT = 12;
const IDLE_LEVELS = Array.from({ length: WAVE_BAR_COUNT }, () => 0.18);

export interface AudioRecorderMeterSnapshot {
  elapsedMs: number;
  levels: number[];
}

export interface AudioRecorderState {
  isRecording: boolean;
  error: string | null;
  /** 读取当前录音实时已录毫秒数（无状态订阅开销，供返回键防误触守卫使用） */
  getElapsedMs: () => number;
  /** 订阅实时计时与 12 柱声波（仅由 RecordingPill 内部消费，避免宿主大组件 18Hz 重渲染） */
  subscribeMeter: (listener: (snapshot: AudioRecorderMeterSnapshot) => void) => () => void;
  /** 开始录音。失败时设置 error 并返回 false（不抛异常，方便调用方直接 toast）。 */
  start: () => Promise<boolean>;
  /** 停止并返回录音字节；返回 null 表示没有有效录音。 */
  stop: () => Promise<RecordedAudio | null>;
  /** 放弃当前录音并释放麦克风。 */
  cancel: () => void;
}

/**
 * 应用内录音：MediaRecorder + getUserMedia + Web Audio AnalyserNode 实时声波。
 *
 * Android WebView 需要 RECORD_AUDIO 运行时权限且 WebChromeClient 要放行
 * onPermissionRequest；不支持或用户拒绝时给出明确中文错误，让用户可以
 * 退回「插入录音文件」，绝不静默失败。
 */
export function useAudioRecorder(): AudioRecorderState {
  const [isRecording, setIsRecording] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const recorderRef = useRef<MediaRecorder | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const chunksRef = useRef<Blob[]>([]);
  const formatRef = useRef<{ mimeType: string; extension: string } | null>(null);
  const startedAtRef = useRef<number>(0);
  const latestElapsedMsRef = useRef<number>(0);
  const latestLevelsRef = useRef<number[]>(IDLE_LEVELS);
  const meterListenersRef = useRef<Set<(snapshot: AudioRecorderMeterSnapshot) => void>>(new Set());

  const audioCtxRef = useRef<AudioContext | null>(null);
  const analyserRef = useRef<AnalyserNode | null>(null);
  const meterTimerRef = useRef<number | null>(null);
  const clockTimerRef = useRef<number | null>(null);

  const notifyMeterListeners = useCallback(() => {
    if (meterListenersRef.current.size === 0) return;
    const snap: AudioRecorderMeterSnapshot = {
      elapsedMs: latestElapsedMsRef.current,
      levels: latestLevelsRef.current,
    };
    for (const listener of meterListenersRef.current) {
      listener(snap);
    }
  }, []);

  const subscribeMeter = useCallback((listener: (snapshot: AudioRecorderMeterSnapshot) => void) => {
    meterListenersRef.current.add(listener);
    listener({
      elapsedMs: latestElapsedMsRef.current,
      levels: latestLevelsRef.current,
    });
    return () => {
      meterListenersRef.current.delete(listener);
    };
  }, []);

  const stopTimersAndAudioCtx = useCallback(() => {
    if (meterTimerRef.current !== null) {
      window.clearInterval(meterTimerRef.current);
      meterTimerRef.current = null;
    }
    if (clockTimerRef.current !== null) {
      window.clearInterval(clockTimerRef.current);
      clockTimerRef.current = null;
    }
    analyserRef.current = null;
    const ctx = audioCtxRef.current;
    audioCtxRef.current = null;
    if (ctx) {
      void ctx.close().catch(() => {});
    }
  }, []);

  const release = useCallback(() => {
    stopTimersAndAudioCtx();
    streamRef.current?.getTracks().forEach((track) => track.stop());
    streamRef.current = null;
    recorderRef.current = null;
    chunksRef.current = [];
    formatRef.current = null;
    startedAtRef.current = 0;
    latestElapsedMsRef.current = 0;
    latestLevelsRef.current = IDLE_LEVELS;
    setIsRecording(false);
    notifyMeterListeners();
  }, [notifyMeterListeners, stopTimersAndAudioCtx]);

  useEffect(() => () => release(), [release]);

  const start = useCallback(async (): Promise<boolean> => {
    setError(null);
    if (typeof MediaRecorder === "undefined" || !navigator.mediaDevices?.getUserMedia) {
      setError("当前环境不支持应用内录音（缺少录音接口），请改用「插入录音文件」");
      return false;
    }
    const format = pickRecordingFormat();
    if (!format) {
      setError("当前环境不支持应用内录音，请改用「插入录音文件」");
      return false;
    }
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      streamRef.current = stream;
      const recorder = format.mimeType
        ? new MediaRecorder(stream, { mimeType: format.mimeType })
        : new MediaRecorder(stream);
      recorderRef.current = recorder;
      formatRef.current = format;
      chunksRef.current = [];
      recorder.ondataavailable = (event) => {
        if (event.data && event.data.size > 0) chunksRef.current.push(event.data);
      };
      recorder.start();
      startedAtRef.current = performance.now();
      latestElapsedMsRef.current = 0;
      latestLevelsRef.current = IDLE_LEVELS;
      setIsRecording(true);
      notifyMeterListeners();

      // Web Audio AnalyserNode 实时声波柱（不可用时自动退回柔和呼吸波形，不阻断录音）
      try {
        const AudioCtx =
          window.AudioContext ||
          (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
        if (AudioCtx) {
          const ctx = new AudioCtx();
          const source = ctx.createMediaStreamSource(stream);
          const analyser = ctx.createAnalyser();
          analyser.fftSize = 128;
          analyser.smoothingTimeConstant = 0.72;
          source.connect(analyser);
          audioCtxRef.current = ctx;
          analyserRef.current = analyser;
        }
      } catch {
        // 忽略个别受限 WebView 音频分析初始化失败
      }

      const freqBuf = new Uint8Array(64);
      let phase = 0;
      meterTimerRef.current = window.setInterval(() => {
        phase += 0.35;
        if (startedAtRef.current > 0) {
          latestElapsedMsRef.current = Math.max(0, performance.now() - startedAtRef.current);
        }
        const analyser = analyserRef.current;
        if (analyser) {
          analyser.getByteFrequencyData(freqBuf);
          latestLevelsRef.current = Array.from({ length: WAVE_BAR_COUNT }, (_, idx) => {
            // 取人声频段（低中频 bin 1..28）映射到 12 柱
            const binIdx = Math.min(freqBuf.length - 1, 1 + idx * 2);
            const raw = (freqBuf[binIdx] ?? 0) / 255;
            const boosted = Math.min(1, raw * 1.45);
            const floor = 0.16 + 0.08 * Math.sin(phase + idx * 0.7);
            return Math.max(floor, boosted);
          });
        } else {
          latestLevelsRef.current = Array.from(
            { length: WAVE_BAR_COUNT },
            (_, idx) => 0.24 + 0.26 * Math.abs(Math.sin(phase + idx * 0.55)),
          );
        }
        notifyMeterListeners();
      }, 75);

      return true;
    } catch (err) {
      release();
      const detail = err instanceof Error ? err.message : String(err ?? "");
      setError(`无法开始录音：${detail}。请检查麦克风权限，或改用「插入录音文件」`);
      return false;
    }
  }, [notifyMeterListeners, release]);

  const stop = useCallback((): Promise<RecordedAudio | null> => {
    const recorder = recorderRef.current;
    if (!recorder || recorder.state === "inactive") {
      release();
      return Promise.resolve(null);
    }
    const extension = formatRef.current?.extension ?? "webm";
    const recordedMs =
      startedAtRef.current > 0 ? Math.max(0, performance.now() - startedAtRef.current) : 0;
    return new Promise((resolve) => {
      recorder.onstop = async () => {
        const blob = new Blob(chunksRef.current, {
          type: formatRef.current?.mimeType || "audio/webm",
        });
        release();
        if (blob.size === 0) {
          setError("录音为空，请重试或改用「插入录音文件」");
          resolve(null);
          return;
        }
        try {
          const rawBytes = new Uint8Array(await blob.arrayBuffer());
          const bytes =
            extension === "webm" && recordedMs > 0
              ? patchWebmDuration(rawBytes, recordedMs)
              : rawBytes;
          resolve({ bytes, extension, durationMs: recordedMs });
        } catch (err) {
          setError(`读取录音失败：${err instanceof Error ? err.message : String(err)}`);
          resolve(null);
        }
      };
      recorder.stop();
    });
  }, [release]);

  const getElapsedMs = useCallback(
    () => (startedAtRef.current > 0 ? Math.max(0, performance.now() - startedAtRef.current) : 0),
    [],
  );

  return { isRecording, error, getElapsedMs, subscribeMeter, start, stop, cancel: release };
}
