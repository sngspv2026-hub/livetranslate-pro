package com.livetranslate.pro.core.audio

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AudioModule {
    @Binds
    @Singleton
    abstract fun bindAudioInput(impl: AudioRecordInput): AudioInput

    @Binds
    @Singleton
    abstract fun bindAudioOutput(impl: LowLatencyAudioTrackOutput): AudioOutput
}
