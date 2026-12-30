package com.appactor.android.pipeline

import android.content.Context
import android.util.AtomicFile
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorEnvironment
import java.io.File
import java.io.FileNotFoundException
import java.util.Properties
import java.util.concurrent.atomic.AtomicLong

/** Public SDK credentials and transport policy only. Identity stays in the identity store. */
internal object AppActorRetryConfiguration {
    private val fileLock = Any()
    private val generation = AtomicLong(0L)

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "appactor/receipt-retry.properties"))

    fun markConfigured(): Long = generation.incrementAndGet()

    fun save(config: AppActorConfiguration) {
        synchronized(fileLock) {
            saveUnlocked(config)
        }
    }

    fun saveIfGeneration(config: AppActorConfiguration, expectedGeneration: Long): Boolean =
        synchronized(fileLock) {
            if (generation.get() != expectedGeneration) return@synchronized false
            saveUnlocked(config)
            true
        }

    private fun saveUnlocked(config: AppActorConfiguration) {
        val properties = Properties().apply {
            setProperty("key", config.apiKey)
            setProperty("url", config.baseUrl)
            setProperty("header", config.headerMode.name)
            setProperty("environment", config.environment.name)
            setProperty("verify", config.options.verifyResponseSignatures.toString())
            setProperty("require", config.options.requireResponseSignatures.toString())
        }
        val target = file(config.applicationContext)
        val stream = target.startWrite()
        try {
            properties.store(stream, null)
            target.finishWrite(stream)
        } catch (failure: Exception) {
            target.failWrite(stream)
            throw failure
        }
    }

    fun load(context: Context): AppActorConfiguration? = synchronized(fileLock) {
        try {
            val properties = Properties()
            file(context).openRead().use { properties.load(it) }
            fun field(key: String) = requireNotNull(properties.getProperty(key))
            AppActorConfiguration(
                context, field("key"), baseUrl = field("url"),
                headerMode = AppActorConfiguration.HeaderMode.valueOf(field("header")),
                environment = AppActorEnvironment.valueOf(field("environment")),
                options = AppActorConfiguration.Options(
                    verifyResponseSignatures = field("verify").toBooleanStrict(),
                    requireResponseSignatures = field("require").toBooleanStrict(),
                ),
            )
        } catch (missing: FileNotFoundException) {
            // Propagate transient read failures so the OS job can reschedule.
            if (file(context).baseFile.exists()) throw missing
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun clear(context: Context) {
        synchronized(fileLock) {
            generation.incrementAndGet()
            file(context).delete()
        }
    }

    fun clearIfGeneration(context: Context, expectedGeneration: Long) {
        synchronized(fileLock) {
            if (generation.get() == expectedGeneration) {
                generation.incrementAndGet()
                file(context).delete()
            }
        }
    }
}
