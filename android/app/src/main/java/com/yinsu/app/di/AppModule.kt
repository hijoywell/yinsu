package com.yinsu.app.di

import android.content.Context
import com.yinsu.app.data.ble.BleManager
import com.yinsu.app.data.local.SettingsStore
import com.yinsu.app.data.local.TokenStore
import com.yinsu.app.data.remote.ApiClient
import com.yinsu.app.data.remote.ApiService
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideApiClient(): ApiClient = ApiClient()

    @Provides
    @Singleton
    fun provideApiService(client: ApiClient): ApiService = ApiService(client)

    @Provides
    @Singleton
    fun provideTokenStore(@ApplicationContext context: Context): TokenStore = TokenStore(context)

    @Provides
    @Singleton
    fun provideSettingsStore(@ApplicationContext context: Context): SettingsStore =
        SettingsStore(context)

    @Provides
    @Singleton
    fun provideBleManager(@ApplicationContext context: Context): BleManager = BleManager(context)
}
