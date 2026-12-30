package com.appactor.android.models

/**
 * Returns a provider ID token (JWT) for the currently signed-in user (e.g. Firebase, Supabase, Clerk),
 * or `null` when no user is signed in.
 *
 * @param forceRefresh `true` when the SDK retries once after a `401` response.
 */
public fun interface AppActorIdentityTokenProvider {
    public suspend fun getToken(forceRefresh: Boolean): String?
}
