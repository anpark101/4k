package com.streamfix;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.text.TextRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

import java.util.ArrayList;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer;

/**
 * Port of Cloudstream's CustomRenderersFactory (FixedNextRenderersFactory.kt):
 * hardware decoders first, then nextlib's FFmpeg software decoders as fallback
 * (DTS / TrueHD / E-AC3 / AC3 audio, HEVC 10-bit etc. that many phones can't play).
 */
@OptIn(markerClass = UnstableApi.class)
public class CustomRenderersFactory extends DefaultRenderersFactory {
    private static final String TAG = "CustomRenderersFactory";
    private final int videoDecoding;
    private final int audioDecoding;

    public CustomRenderersFactory(Context context, int videoDecoding, int audioDecoding) {
        super(context);
        this.videoDecoding = videoDecoding;
        this.audioDecoding = audioDecoding;
        setEnableDecoderFallback(true);
    }

    @Override
    protected void buildVideoRenderers(Context context, int extensionRendererMode, MediaCodecSelector mediaCodecSelector,
                                       boolean enableDecoderFallback, Handler eventHandler,
                                       VideoRendererEventListener eventListener, long allowedVideoJoiningTimeMs,
                                       ArrayList<Renderer> out) {
        super.buildVideoRenderers(context, videoDecoding, mediaCodecSelector, enableDecoderFallback, eventHandler,
                eventListener, allowedVideoJoiningTimeMs, out);
        if (videoDecoding == EXTENSION_RENDERER_MODE_OFF) return;
        int index = out.size();
        if (videoDecoding == EXTENSION_RENDERER_MODE_PREFER) index--;
        try {
            out.add(Math.max(0, index), new FfmpegVideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener,
                    MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY));
            Log.i(TAG, "Loaded FfmpegVideoRenderer.");
        } catch (Throwable e) {
            Log.e(TAG, "FfmpegVideoRenderer failed", e);
        }
    }

    /** nextlib's text renderer causes ERROR_CODE_FAILED_RUNTIME_CHECK — use the plain one (same as Cloudstream). */
    @Override
    protected void buildTextRenderers(Context context, TextOutput output, Looper outputLooper,
                                      int extensionRendererMode, ArrayList<Renderer> out) {
        out.add(new TextRenderer(output, outputLooper));
    }

    @Override
    protected void buildAudioRenderers(Context context, int extensionRendererMode, MediaCodecSelector mediaCodecSelector,
                                       boolean enableDecoderFallback, AudioSink audioSink, Handler eventHandler,
                                       AudioRendererEventListener eventListener, ArrayList<Renderer> out) {
        super.buildAudioRenderers(context, audioDecoding, mediaCodecSelector, enableDecoderFallback, audioSink,
                eventHandler, eventListener, out);
        if (audioDecoding == EXTENSION_RENDERER_MODE_OFF) return;
        int index = out.size();
        if (audioDecoding == EXTENSION_RENDERER_MODE_PREFER) index--;
        try {
            out.add(Math.max(0, index), new FfmpegAudioRenderer(eventHandler, eventListener, audioSink));
            Log.i(TAG, "Loaded FfmpegAudioRenderer.");
        } catch (Throwable e) {
            Log.e(TAG, "FfmpegAudioRenderer failed", e);
        }
    }
}
