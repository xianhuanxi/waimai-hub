package com.huanxi.waimaihub.next.core;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import com.huanxi.waimaihub.next.data.Prefs;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * 语音提醒。
 *
 * 5.9.1 起**不再让路**：原来判断「平台在出声就不念」是靠猜（AudioManager.isMusicActive），
 * 平台可能只是在放背景音、也可能压根没播 —— 结果一声都没有。现在一律自己念一遍，
 * 常见代价只是和平台的声音重一句，比漏一单便宜得多。
 *
 * 另一个 5.9.1 的修正是**串行播报**：
 * 旧实现每条都 QUEUE_FLUSH，三条同时到会互相打断，用户只听到最后一句（实测日志里
 * `wmvoice speak` 打了三条，听感只有一条）。现在改成自己排队、等上一条 onDone 再念下一条，
 * 一句都不会丢；队列最多挂 5 条，多的丢最旧的（和提醒队列一致）。
 *
 * 5.9.90 加两个设置项（见 Prefs.voiceSilent / Prefs.voiceVolumeMode）：
 *   · 静音时也播报：静音（铃声静音/振动，或媒体音量为 0）时默认也念；不勾选则静音时不念。
 *     静音且媒体被压成 0 时改走 STREAM_ALARM（闹钟流静音模式下照样出声）。
 *   · 播报音量：跟随系统 / 固定 50% / 最大音量。固定/最大只在念的那几秒临时改系统流音量，
 *     onDone / onError / 超时后立刻还原（不影响用户平时设的音量）。
 * 两项可叠加：静音播报 + 固定 50% → 任何情况都 50%；不勾选静音播报 + 最大音量 →
 * 只要不是静音就最大声。
 */
public final class Voice {

    private static final String TAG = "wmvoice";

    /** 两句之间留一点静默，否则连着念听起来糊成一片 */
    private static final long GAP_MS = 300L;
    /** 队列上限：突然来 20 条消息时别把三十秒的话全排上 */
    private static final int MAX_QUEUE = 5;
    /** onDone 没回来的兜底（个别机型 TTS 引擎不回调），按最长句子估 */
    private static final long STUCK_MS = 12_000L;

    private static TextToSpeech tts;
    private static boolean ready = false;
    private static boolean broken = false;

    /** 应用上下文（读设置用）与音频管理器（查静音 / 改临时音量） */
    private static Context appCtx;
    private static AudioManager audioMgr;

    /** 临时改过的系统音量：念完要还原。同一时刻只念一句，所以单槽够用 */
    private static int restoreStream = -1;
    private static int restoreVol = -1;

    /** TTS 音频属性：媒体流（正常）与闹钟流（静音时绕过） */
    private static final AudioAttributes ATTR_MEDIA = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();
    private static final AudioAttributes ATTR_ALARM = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ArrayDeque<String> queue = new ArrayDeque<>();
    private static boolean speaking = false;
    /** 正在念的那一句的 id。超时定时器和 onDone 都靠它认领，防止上一句的定时器误伤下一句 */
    private static String curId = "";

    private Voice() {}

    public static synchronized void init(Context c) {
        if (c != null) {
            appCtx = c.getApplicationContext();
            if (audioMgr == null && appCtx != null) {
                try { audioMgr = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE); } catch (Throwable ignored) {}
            }
        }
        if (tts != null || broken) return;
        final Context app = c.getApplicationContext();
        try {
            tts = new TextToSpeech(app, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    synchronized (Voice.class) {
                        if (status != TextToSpeech.SUCCESS) {
                            broken = true;
                            Log.w(TAG, "init fail status=" + status);
                            return;
                        }
                        int r = tts.setLanguage(Locale.CHINA);
                        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                            broken = true;
                            Log.w(TAG, "中文语音包缺失 r=" + r);
                            return;
                        }
                        tts.setSpeechRate(1.05f);
                        tts.setPitch(1.0f);
                        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                            @Override public void onStart(String id) {}

                            @Override public void onDone(String id) {
                                /* 念完一句 → 招呼下一句。回调在 TTS 引擎线程，必须转回主线程 */
                                synchronized (Voice.class) {
                                    if (!ready) return;
                                    /* 只认当前这一句：QUEUE_FLUSH 后旧引擎可能补发上一个 id 的 onDone */
                                    if (id != null && !id.equals(curId)) return;
                                    speaking = false;
                                    curId = "";
                                }
                                restoreVolume();
                                Log.d(TAG, "done " + id);
                                UI.postDelayed(Voice::pump, GAP_MS);
                            }

                            @Override public void onError(String id) {
                                synchronized (Voice.class) {
                                    if (id != null && !id.equals(curId)) return;
                                    speaking = false;
                                    curId = "";
                                }
                                restoreVolume();
                                Log.w(TAG, "error " + id);
                                UI.postDelayed(Voice::pump, GAP_MS);
                            }
                        });
                        ready = true;
                        Log.d(TAG, "tts ready");
                        pump();
                    }
                }
            });
        } catch (Throwable t) {
            broken = true;
            Log.w(TAG, "tts create fail", t);
        }
    }

    /**
     * 平台页面此刻是否**真的**在出声。
     *
     * 5.9.1 起提醒不再靠它让路，只留作诊断参考（比如排查「平台音量为 0 却没报警」）。
     */
    public static boolean platformAudioActive(Context c) {
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null || !am.isMusicActive()) return false;
            return am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 排一句到队尾。没初始化也照收，就绪后自动开始念。 */
    public static synchronized void speak(Context c, String text) {
        if (text == null || text.trim().isEmpty()) return;
        init(c);
        if (broken) return;
        queue.addLast(text.trim());
        while (queue.size() > MAX_QUEUE) queue.pollFirst();
        Log.d(TAG, "queued(" + queue.size() + "): " + text);
        pump();
    }

    /** 这一句怎么念：走哪条流、要不要临时改音量 */
    private static final class Plan {
        boolean skip;      // 静音且未勾选「静音时也播报」→ 这一句不念
        boolean alarm;     // 走闹钟流（静音且媒体被压成 0 时绕过）
        int stream = AudioManager.STREAM_MUSIC;
        int setVol = -1;   // 需要临时设到的档位；-1 = 保持系统当前音量
    }

    /**
     * 按当前系统状态 + 两个设置项决定这一句怎么念：
     *   静音判定 = 铃声静音/振动，或媒体音量为 0（两者任一）。
     *   静音 + 未勾选「静音时也播报」→ 跳过不念。
     *   静音 + 已勾选：媒体被压成 0 时走闹钟流（静音下照响）；媒体还有音量就直接念。
     *   非静音：最大音量 → 临时拉满媒体流；固定 50% → 临时设到一半；跟随系统 → 不动音量。
     */
    private static Plan planFor(AudioManager am) {
        Plan p = new Plan();
        if (am == null || appCtx == null) return p;
        int ringer, mVol, mMax, aMax;
        try {
            ringer = am.getRingerMode();
            mVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            mMax = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            aMax = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_ALARM));
        } catch (Throwable t) {
            return p;
        }
        boolean ringerMuted = ringer == AudioManager.RINGER_MODE_SILENT
                || ringer == AudioManager.RINGER_MODE_VIBRATE;
        boolean mediaZero = mVol <= 0;
        boolean silent = ringerMuted || mediaZero;
        if (silent && !Prefs.voiceSilent(appCtx)) {
            p.skip = true;
            return p;
        }
        int mode = Prefs.voiceVolumeMode(appCtx);
        if (ringerMuted && mediaZero) {
            /* 静音模式把媒体也压成 0：改走闹钟流（静音下闹钟流照样出声）。
               最大 → 闹钟流满档；固定 50% → 一半；跟随系统在静音下没有可跟的，按 50%。 */
            p.alarm = true;
            p.stream = AudioManager.STREAM_ALARM;
            p.setVol = mode == Prefs.VOL_MAX ? aMax : Math.max(1, Math.round(aMax * 0.5f));
            return p;
        }
        if (mediaZero) {
            /* 铃声正常、只是媒体音量为 0：临时把媒体音量抬起来再念 */
            p.setVol = mode == Prefs.VOL_MAX ? mMax : Math.max(1, Math.round(mMax * 0.5f));
            return p;
        }
        /* 媒体有音量（含铃声静音但媒体音量 > 0：Android 下媒体流照样出声） */
        if (mode == Prefs.VOL_MAX) p.setVol = mMax;
        else if (mode == Prefs.VOL_HALF) p.setVol = Math.max(1, Math.round(mMax * 0.5f));
        return p;
    }

    /** 把本句需要的临时音量设好，并记住原值 */
    private static void applyVolume(Plan p) {
        if (p.setVol < 0 || audioMgr == null) return;
        try {
            int cur = audioMgr.getStreamVolume(p.stream);
            int max = Math.max(1, audioMgr.getStreamMaxVolume(p.stream));
            int target = Math.max(1, Math.min(max, p.setVol));
            if (cur == target) return;   // 已经是这个音量：不动，也不用还原
            audioMgr.setStreamVolume(p.stream, target, 0);
            restoreStream = p.stream;
            restoreVol = cur;
        } catch (Throwable t) {
            /* 个别 ROM 在不允许改音量的场景（如勿扰）会抛异常：按系统当前音量念，不还原 */
            restoreStream = -1;
            restoreVol = -1;
            Log.w(TAG, "setStreamVolume fail: " + t);
        }
    }

    /** 还原临时改过的系统音量（念完 / 失败 / 超时 / 下一句前兜底都调） */
    private static void restoreVolume() {
        int stream = restoreStream, vol = restoreVol;
        restoreStream = -1;
        restoreVol = -1;
        if (stream < 0 || vol < 0 || audioMgr == null) return;
        try {
            audioMgr.setStreamVolume(stream, vol, 0);
        } catch (Throwable t) {
            Log.w(TAG, "restoreStreamVolume fail: " + t);
        }
    }

    /** 主线程驱动：没在念就取队头念一句。 */
    private static void pump() {
        final String text;
        final String id;
        final Plan plan;
        synchronized (Voice.class) {
            if (!ready || broken || speaking) return;
            String pick = null;
            Plan pk = null;
            while (!queue.isEmpty()) {
                String cand = queue.pollFirst();
                Plan cp = planFor(audioMgr);
                if (cp.skip) {
                    Log.d(TAG, "silent, skip: " + cand);
                    continue;
                }
                pick = cand;
                pk = cp;
                break;
            }
            if (pick == null) return;
            text = pick;
            plan = pk;
            speaking = true;
            id = "wm" + System.nanoTime();
            curId = id;
        }
        /* 上一句万一没来得及还原（异常路径），下一句开念前先兜底 */
        restoreVolume();

        /* 调用引擎放在锁外：个别 ROM 的 TTS 会在 speak 内同步回调 onDone，抱着锁会死锁 */
        try {
            tts.setAudioAttributes(plan.alarm ? ATTR_ALARM : ATTR_MEDIA);
        } catch (Throwable ignored) {}
        applyVolume(plan);

        Bundle params = new Bundle();
        /* KEY_PARAM_STREAM 是老引擎认的；新引擎认 setAudioAttributes，两个都带上 */
        params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, plan.stream);
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f);
        try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id);
            Log.d(TAG, "speak[" + (plan.alarm ? "alarm" : "media")
                    + (plan.setVol >= 0 ? " set=" + plan.setVol : " keep")
                    + "]: " + text);
        } catch (Throwable t) {
            synchronized (Voice.class) {
                if (id.equals(curId)) { speaking = false; curId = ""; }
            }
            restoreVolume();
            Log.w(TAG, "speak fail", t);
            UI.postDelayed(Voice::pump, GAP_MS);
            return;
        }
        /* 引擎不回调 onDone 的机型（实测个别定制 ROM 会漏），别让队列卡死。
           注意必须用 id 认领：否则上一句排的定时器会在下一句刚开始念时误判「超时」。 */
        UI.postDelayed(() -> {
            synchronized (Voice.class) {
                if (!id.equals(curId) || !speaking) return;
                speaking = false;
                curId = "";
            }
            restoreVolume();
            Log.w(TAG, "onDone 超时，继续下一条");
            pump();
        }, STUCK_MS);
    }

    /** 首次进入时如果一句话都还没排，什么都不做（保留给设置页「测试语音」用）。 */
    public static synchronized int pending() {
        return queue.size() + (speaking ? 1 : 0);
    }
}
