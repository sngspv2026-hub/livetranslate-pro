package com.livetranslate.pro.core.glossary

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object GlossaryModule {
    @Provides
    @Singleton
    fun provideGlossaryDatabase(@ApplicationContext context: Context): GlossaryDatabase =
        Room.databaseBuilder(context, GlossaryDatabase::class.java, "livetranslate_glossary.db")
            .fallbackToDestructiveMigration()
            .build()

    @Provides
    fun provideGlossaryDao(db: GlossaryDatabase): GlossaryDao = db.glossaryDao()
}
