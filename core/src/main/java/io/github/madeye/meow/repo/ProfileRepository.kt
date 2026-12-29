package io.github.madeye.meow.repo

import io.github.madeye.meow.Core
import io.github.madeye.meow.bg.MeowInstance
import io.github.madeye.meow.core.MeowCore
import io.github.madeye.meow.database.ClashProfile
import io.github.madeye.meow.database.PrivateDatabase
import io.github.madeye.meow.database.storeFetched
import io.github.madeye.meow.subscription.SubscriptionService
import io.github.madeye.meow.vpn.ConfigReloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Profile and subscription CRUD for the UI.
 *
 * The database is still built with `allowMainThreadQueries()` because
 * `BaseService` reads the selected profile synchronously on the service's main
 * thread. UI code must not rely on that — everything here hops to IO.
 *
 * Writes that can change what the engine runs go through
 * [ConfigReloader.applying], so a connected VPN picks them up.
 */
class ProfileRepository(
    private val reloader: ConfigReloader = ConfigReloader.default,
) {

    private val dao get() = PrivateDatabase.profileDao

    fun observeAll(): Flow<List<ClashProfile>> = dao.observeAll()

    fun observeSelected(): Flow<ClashProfile?> = dao.observeSelected()

    suspend fun getAll(): List<ClashProfile> = withContext(Dispatchers.IO) { dao.getAll() }

    suspend fun getById(id: Long): ClashProfile? = withContext(Dispatchers.IO) { dao.getById(id) }

    suspend fun getSelected(): ClashProfile? = withContext(Dispatchers.IO) { dao.getSelected() }

    suspend fun select(id: Long) = withContext(Dispatchers.IO) {
        reloader.applying { dao.select(id) }
    }

    suspend fun add(name: String, url: String): ClashProfile =
        SubscriptionService.addSubscription(name, url)

    suspend fun addLocal(name: String, yamlContent: String): ClashProfile =
        SubscriptionService.addLocal(name, yamlContent)

    /**
     * Copies [id]'s config into a new local profile named [name]: the YAML
     * only, not the URL, plan figures or selection, so the copy is the user's
     * to edit while the original keeps following its provider. Null when the
     * source is gone or has no config to copy.
     */
    suspend fun duplicate(id: Long, name: String): ClashProfile? {
        val source = getById(id)?.takeIf { it.yamlContent.isNotEmpty() } ?: return null
        return SubscriptionService.addLocal(name, source.yamlContent)
    }

    /**
     * Renames/re-points a subscription and immediately re-fetches it. A local
     * profile (empty [url]) is only renamed.
     */
    suspend fun update(id: Long, name: String, url: String) = withContext(Dispatchers.IO) {
        reloader.applying {
            val existing = dao.getById(id) ?: return@applying
            existing.name = name
            existing.url = url
            dao.update(existing)
            if (url.isNotEmpty()) {
                dao.storeFetched(SubscriptionService.fetchSubscription(existing))
            }
        }
    }

    /** Stores the background refresh schedule. Unlike [update], no re-fetch. */
    suspend fun setAutoUpdate(id: Long, enabled: Boolean, intervalHours: Int) = withContext(Dispatchers.IO) {
        dao.updateAutoUpdate(id, enabled, intervalHours)
    }

    suspend fun delete(id: Long) = withContext(Dispatchers.IO) {
        dao.getById(id)?.let(dao::delete)
    }

    /**
     * Re-downloads a subscription. With [onlyIfUnedited] a config the user
     * edits while the fetch runs is kept and the download dropped: background
     * updates must not discard edits, while a manual refresh asks to overwrite.
     */
    suspend fun refresh(id: Long, onlyIfUnedited: Boolean = false) = withContext(Dispatchers.IO) {
        reloader.applying {
            val profile = dao.getById(id) ?: return@applying
            if (profile.url.isEmpty()) return@applying
            dao.storeFetched(SubscriptionService.fetchSubscription(profile), onlyIfUnedited)
        }
    }

    /**
     * Saves the YAML editor's text. Local profiles only: a subscription's
     * config belongs to its provider, so the app never writes it and the DAO
     * ignores the call; edit a copy ([duplicate]) instead.
     */
    suspend fun updateYaml(id: Long, yaml: String) = withContext(Dispatchers.IO) {
        reloader.applying { dao.updateYamlContent(id, yaml) }
    }

    /** Restores the last downloaded YAML and returns it. */
    suspend fun revertYaml(id: Long): String = withContext(Dispatchers.IO) {
        reloader.applying { dao.revertYamlContent(id) }
        dao.getById(id)?.yamlContent.orEmpty()
    }

    suspend fun saveSelectedProxy(id: Long, proxyName: String) = withContext(Dispatchers.IO) {
        dao.updateSelectedProxy(id, proxyName)
    }
}

/**
 * Validates a Clash config through the Rust engine — the UI never parses YAML
 * itself, so the editor and the engine can never disagree.
 *
 * Prepare here even if the activity is warming up the same home. Background
 * refreshes can also validate without ever launching the activity.
 */
class ConfigValidator(
    private val prepare: () -> Unit = { MeowInstance.prepareEngineHome(Core.app) },
    private val validateNative: (String) -> String? = { yaml ->
        if (MeowCore.nativeValidateConfig(yaml) == 0) null else MeowCore.nativeGetLastError()
    },
) {
    /** Null on success, otherwise a preparation or validation error. */
    suspend fun validate(yaml: String): String? = withContext(Dispatchers.IO) {
        try {
            prepare()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "Failed to prepare the engine home")
            return@withContext "Could not prepare the engine home"
        }
        validateNative(yaml)
    }
}
