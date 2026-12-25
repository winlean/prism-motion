package com.zxhhyj.kap.compose

/** 可撤销的单宿主令牌；旧 View 的迟到回调和清理不能触碰新绑定。 / Revocable single-host tokens prevent stale View callbacks from touching new bindings. */
internal class KtxHostOwnership<T> {
    private var nextToken = 0L
    private var currentToken: Long? = null
    private var snapshot: T? = null

    @Synchronized
    fun claim(): Long {
        val token = ++nextToken
        currentToken = token
        snapshot = null
        return token
    }

    @Synchronized
    fun owns(token: Long): Boolean = currentToken == token

    @Synchronized
    fun hasOwner(): Boolean = currentToken != null

    @Synchronized
    fun bind(token: Long, value: T): Boolean {
        if (currentToken != token) return false
        snapshot = value
        return true
    }

    @Synchronized
    fun clear(token: Long) {
        if (currentToken == token) snapshot = null
    }

    @Synchronized
    fun release(token: Long) {
        if (currentToken == token) revoke()
    }

    @Synchronized
    fun revoke() {
        currentToken = null
        snapshot = null
    }

    @Synchronized
    fun value(): T? = snapshot
}
