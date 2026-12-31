package com.carplayer.app

import android.media.AudioDeviceInfo

/**
 * Motore di riproduzione usato da [PlaybackService].
 *
 * Le implementazioni sono [PcmEngine] (percorso diretto) ed [ExoEngine] (AndroidX
 * Media3): decodifica e scrittura audio avvengono su thread dedicati o interni alla
 * libreria, quindi l'interfaccia non viene mai bloccata dalle operazioni sull'audio.
 */
interface PlayerEngine {
    var onPrepared: (() -> Unit)?
    var onCompletion: (() -> Unit)?
    var onError: ((String) -> Unit)?

    fun load(path: String, startMs: Int)
    fun start(): Boolean
    fun pause()
    fun seekTo(ms: Int)
    fun setVolume(v: Float)

    /**
     * Velocità e tono insieme (effetto vinile) per lo scratch DJ: 1 = normale.
     * Chi non lo supporta resta neutro; i due motori reali lo implementano.
     */
    fun setSpeed(speed: Float) { }
    fun setPreferredDevice(d: AudioDeviceInfo?)
    val positionMs: Int
    val durationMs: Int
    val isPlaying: Boolean

    /** Livello del suono (0..1) per le animazioni; 0 se il motore non lo misura. */
    val level: Float get() = 0f

    fun release()
}
