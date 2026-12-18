package com.sonarpresence.web

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * PIN login for the browser page. A correct PIN gives a random session token (sent as a
 * cookie). Wrong PINs lock the login for a while, doubling each time, so a 6-digit PIN
 * cannot be guessed by trying every value.
 */
class PinAuth(
    private val pin: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sessionMs: Long = 12 * 60 * 60 * 1000L,
    private val freeTries: Int = 5,
    private val firstLockMs: Long = 60_000L,
    private val maxLockMs: Long = 15 * 60_000L,
) {
    sealed class Result {
        class Ok(val token: String) : Result()
        object Wrong : Result()
        class Locked(val secondsLeft: Int) : Result()
    }

    private val random = SecureRandom()
    private val tokens = HashMap<String, Long>()
    private var failures = 0
    private var lockedUntil = 0L
    private var nextLockMs = firstLockMs

    @Synchronized
    fun login(attempt: String): Result {
        val now = clock()
        if (now < lockedUntil) return Result.Locked(((lockedUntil - now + 999) / 1000).toInt())
        val expected = pin()
        val ok = expected.isNotEmpty() && MessageDigest.isEqual(
            attempt.trim().toByteArray(StandardCharsets.UTF_8), expected.toByteArray(StandardCharsets.UTF_8))
        if (!ok) {
            failures++
            if (failures >= freeTries) {
                lockedUntil = now + nextLockMs
                nextLockMs = minOf(nextLockMs * 2, maxLockMs)
                failures = 0
                return Result.Locked(((lockedUntil - now) / 1000).toInt())
            }
            return Result.Wrong
        }
        failures = 0
        nextLockMs = firstLockMs
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        tokens.entries.removeIf { it.value < now }
        tokens[token] = now + sessionMs
        return Result.Ok(token)
    }

    @Synchronized
    fun isValid(token: String?): Boolean {
        if (token.isNullOrEmpty()) return false
        val exp = tokens[token] ?: return false
        if (exp < clock()) {
            tokens.remove(token)
            return false
        }
        return true
    }

    @Synchronized
    fun logout(token: String?) {
        if (token != null) tokens.remove(token)
    }

    /** Call when the PIN changes: everyone has to log in again. */
    @Synchronized
    fun revokeAll() {
        tokens.clear()
        failures = 0
        lockedUntil = 0
        nextLockMs = firstLockMs
    }

    companion object {
        fun newPin(digits: Int = 6): String {
            val r = SecureRandom()
            return (1..digits).joinToString("") { r.nextInt(10).toString() }
        }
    }
}
