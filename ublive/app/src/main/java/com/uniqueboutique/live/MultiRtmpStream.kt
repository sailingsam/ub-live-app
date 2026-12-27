package com.uniqueboutique.live

import android.content.Context
import android.media.MediaCodec
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.library.base.StreamBase
import com.pedro.library.util.streamclient.StreamBaseClient
import com.pedro.rtmp.rtmp.RtmpClient
import java.nio.ByteBuffer

/**
 * One camera + one encoder, sent to several RTMP servers at the same time.
 * The video is encoded once, so three destinations cost the phone the same work as one
 * (only the upload is three times bigger).
 */
class MultiRtmpStream(context: Context, checkers: List<ConnectChecker>) :
  StreamBase(context, Camera2Source(context), MicrophoneSource()) {

  val clients: List<RtmpClient> = checkers.map { RtmpClient(it) }

  val camera: Camera2Source get() = videoSource as Camera2Source
  val microphone: MicrophoneSource get() = audioSource as MicrophoneSource

  /** Start the camera/encoders (if needed) and connect one destination. */
  fun connect(index: Int, url: String) {
    if (!isStreaming) startStream("")
    val size = getVideoResolution()
    clients[index].setVideoResolution(size.width, size.height)
    clients[index].setFps(getVideoFps())
    clients[index].connect(url)
  }

  /** Try this destination again after [delayMs]. False if the library refuses (bad address). */
  fun retry(index: Int, delayMs: Long, reason: String): Boolean {
    val client = clients[index]
    if (!client.shouldRetry(reason)) return false
    requestKeyframe()
    client.reConnect(delayMs)
    return true
  }

  fun disconnect(index: Int) = clients[index].disconnect()

  override fun getStreamClient(): StreamBaseClient =
    throw IllegalStateException("Use clients[index] in MultiRtmpStream")

  override fun startStreamImp(endPoint: String) {}

  override fun stopStreamImp() {
    clients.forEach { it.disconnect() }
  }

  override fun setVideoCodecImp(codec: VideoCodec) = clients.forEach { it.setVideoCodec(codec) }
  override fun setAudioCodecImp(codec: AudioCodec) = clients.forEach { it.setAudioCodec(codec) }

  override fun onAudioInfoImp(sampleRate: Int, isStereo: Boolean) =
    clients.forEach { it.setAudioInfo(sampleRate, isStereo) }

  override fun onVideoInfoImp(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) =
    clients.forEach { it.setVideoInfo(sps.duplicate(), pps?.duplicate(), vps?.duplicate()) }

  override fun getAudioDataImp(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo) =
    clients.forEach { it.sendAudio(audioBuffer.duplicate(), info) }

  override fun getVideoDataImp(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) =
    clients.forEach { it.sendVideo(videoBuffer.duplicate(), info) }
}
