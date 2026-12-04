package app.lawnchair.nexus.news

import app.lawnchair.nexus.net.NexusTransport
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The last feed the server gave, as a JSON file in [dir] (the app's cache directory, so the system
 * may clear it and nothing depends on it). One file per server and signed-in person: the name is a
 * SHA-256 of both, so a different person or server never reads another's news, and writing a new
 * one removes the others (a new sign-in is a new session key, which would otherwise leave a file
 * behind each time). Every failure is a miss; the cache is only ever a head start.
 */
class NewsCache(private val dir: File) {

    private fun stem(serverUrl: String, authKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$serverUrl\u0000$authKey".toByteArray())
        return PREFIX + digest.joinToString("") { "%02x".format(it) }
    }

    /** The file of this person's feed on this server; each [section] (`now`, `ai`, `papers`) has its own. */
    fun fileFor(serverUrl: String, authKey: String, section: String? = null): File =
        File(dir, stem(serverUrl, authKey) + (section?.let { "-$it" } ?: "") + SUFFIX)

    fun read(serverUrl: String, authKey: String, section: String? = null): NewsFeed? =
        runCatching { parseNewsFeed(fileFor(serverUrl, authKey, section).readText()) }.getOrNull()

    fun write(serverUrl: String, authKey: String, feed: NewsFeed, section: String? = null) {
        runCatching {
            dir.mkdirs()
            val file = fileFor(serverUrl, authKey, section)
            // Through a temporary name, so a write cut short never replaces a good copy.
            val partial = File(dir, file.name + ".tmp")
            partial.writeText(feed.toJson())
            if (!partial.renameTo(file)) partial.delete()
            // Anything of another server or person goes; the other sections of this one stay.
            val mine = stem(serverUrl, authKey)
            dir.listFiles()
                ?.filter { it.name.startsWith(PREFIX) && !it.name.startsWith(mine) }
                ?.forEach { it.delete() }
        }
    }

    /**
     * Follows a star into this person's saved copies, so it is still there when the page opens without
     * the network: the copies that hold [item] get its flag, and the Favorites copy (if there is one)
     * gains the card or loses it, newest first as the server orders it.
     */
    fun markFavorite(serverUrl: String, authKey: String, item: NewsItem, favorite: Boolean) =
        follow(serverUrl, authKey, item, "saved", favorite) { it.copy(favorite = favorite) }

    /** The same for a Read mark: the Read copy gains the card or loses it. */
    fun markRead(serverUrl: String, authKey: String, item: NewsItem, read: Boolean) =
        follow(serverUrl, authKey, item, "read", read) { it.copy(read = read) }

    /** The same for a Not-interesting mark: the copies that hold the card get the flag, and no list gains it. */
    fun markNotInterested(serverUrl: String, authKey: String, item: NewsItem, notInterested: Boolean) =
        follow(serverUrl, authKey, item, null, notInterested) { it.copy(notInterested = notInterested) }

    private fun follow(
        serverUrl: String,
        authKey: String,
        item: NewsItem,
        special: String?,
        member: Boolean,
        change: (NewsItem) -> NewsItem,
    ) {
        for (section in SECTIONS) {
            val feed = read(serverUrl, authKey, section) ?: continue
            if (feed.items.any { it.id == item.id }) write(serverUrl, authKey, feed.updated(item.id, change), section)
        }
        val copy = special?.let { read(serverUrl, authKey, it) } ?: return
        val others = copy.items.filter { it.id != item.id }
        val items = if (member) {
            (others + change(item)).sortedWith(compareByDescending<NewsItem> { it.publishedAt }.thenByDescending { it.id })
        } else {
            others
        }
        write(serverUrl, authKey, copy.copy(items = items), special)
    }

    private companion object {
        const val PREFIX = "news-"
        const val SUFFIX = ".json"

        /** Every list that can hold a card; the first is the page of everything an older launcher asked for. */
        val SECTIONS = listOf(null, "now", "ai", "papers", "norway", "saved", "read")
    }
}

/**
 * The News page's data: what the phone saved of this person's feed, and the server's latest, saved
 * as it arrives. The page shows [saved] first and refreshes behind it; a failed refresh (no network,
 * a 401, a timeout, a feed that will not parse) returns null and leaves the saved copy where it is,
 * so the page never has an error to show. Calls are serialised, so a slow one cannot land after a
 * newer one and overwrite it.
 */
class NewsRepository(
    private val transport: NexusTransport,
    private val cache: NewsCache,
    private val serverUrl: String,
    private val authKey: String,
) {
    private val calls = Mutex()

    /** The saved copy of [section] for this server and person, or null. */
    suspend fun saved(section: String? = null): NewsFeed? =
        withContext(Dispatchers.IO) { cache.read(serverUrl, authKey, section) }

    /** The server's first page of [section], saved; null when it could not be had. */
    suspend fun load(section: String? = null): NewsFeed? = calls.withLock { fetch(section) }

    /**
     * The page of [section] after [cursor] (a `nextCursor`), not saved: the saved copy is the first
     * page. With a [query] it is the next page of that search. Null when it could not be had.
     */
    suspend fun more(section: String?, cursor: String, query: String? = null): NewsFeed? = calls.withLock {
        attempt(LOAD_TIMEOUT_MS) { transport.newsFeed(serverUrl, authKey, LIMIT, cursor, section, query) }
    }

    /**
     * The first page of the articles in [section] that say [query], found by the server in everything
     * it holds (the phone only has the pages it has loaded). Not saved. Null when it could not be had,
     * and the page then keeps filtering what it has.
     */
    suspend fun search(section: String?, query: String): NewsFeed? = calls.withLock {
        attempt(LOAD_TIMEOUT_MS) { transport.newsFeed(serverUrl, authKey, LIMIT, null, section, query) }
    }

    /**
     * Stars or un-stars [item] on the server and answers whether it is starred now, or null when the
     * server could not be asked (nothing changed there). The saved copies follow ([NewsCache.markFavorite]).
     */
    suspend fun setFavorite(item: NewsItem, favorite: Boolean): Boolean? = calls.withLock {
        attempt(LOAD_TIMEOUT_MS) { transport.newsFavorite(serverUrl, authKey, item.id, favorite) }?.also { now ->
            withContext(Dispatchers.IO) { cache.markFavorite(serverUrl, authKey, item, now) }
        }
    }

    /**
     * Marks [item] read or unread on the server and answers whether it is marked now, or null when the
     * server could not be asked. The saved copies follow ([NewsCache.markRead]).
     */
    suspend fun setRead(item: NewsItem, read: Boolean): Boolean? = calls.withLock {
        attempt(LOAD_TIMEOUT_MS) { transport.newsRead(serverUrl, authKey, item.id, read) }?.also { now ->
            withContext(Dispatchers.IO) { cache.markRead(serverUrl, authKey, item, now) }
        }
    }

    /**
     * Marks [item] not interesting, or takes the mark back, on the server and answers whether it is
     * marked now, or null when the server could not be asked. The saved copies follow
     * ([NewsCache.markNotInterested]).
     */
    suspend fun setNotInterested(item: NewsItem, notInterested: Boolean): Boolean? = calls.withLock {
        attempt(LOAD_TIMEOUT_MS) { transport.newsNotInterested(serverUrl, authKey, item.id, notInterested) }?.also { now ->
            withContext(Dispatchers.IO) { cache.markNotInterested(serverUrl, authKey, item, now) }
        }
    }

    private suspend fun fetch(section: String?): NewsFeed? =
        attempt(LOAD_TIMEOUT_MS) { transport.newsFeed(serverUrl, authKey, LIMIT, null, section) }?.also { save(it, section) }

    private suspend fun save(feed: NewsFeed, section: String?) =
        withContext(Dispatchers.IO) { cache.write(serverUrl, authKey, feed, section) }

    /** Null on any failure or when [timeoutMs] passes: the socket has no read timeout of its own. */
    private suspend fun <T : Any> attempt(timeoutMs: Long, call: suspend () -> T): T? =
        try {
            withTimeoutOrNull(timeoutMs) { call() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    companion object {
        /** How many cards one `feed` call asks for. */
        const val LIMIT = 50
        private const val LOAD_TIMEOUT_MS = 30_000L
    }
}
