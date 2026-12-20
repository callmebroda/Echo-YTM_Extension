package dev.brahmkshatriya.echo.extension.auth

/**
 * The signed-in session, kept where the streaming path can reach it.
 *
 * An anonymous player call is answered with LOGIN_REQUIRED ("confirm you're not a bot"), so the
 * cookie and SAPISID-derived authorization have to travel with the request.
 */
object AuthSession {
    @Volatile
    var cookie: String? = null

    @Volatile
    var authorization: String? = null

    fun set(cookie: String?, authorization: String?) {
        this.cookie = cookie
        this.authorization = authorization
    }

    fun clear() = set(null, null)
}
