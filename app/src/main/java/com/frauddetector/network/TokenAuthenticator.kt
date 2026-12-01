/**
 * TokenAuthenticator.kt — Access Token 過期自動刷新
 *
 * 所屬模組：network（網路層）
 *
 * 當任一 API 回傳 401 時，OkHttp 會呼叫 [authenticate]。
 * 這裡以 refresh_token 換發新的 access_token，成功後用新 Token 重試原請求；
 * 失敗（refresh_token 也過期/無效）則清除本地 Token，讓使用者回到登入頁重新登入。
 *
 * 注意：內部換發權杖使用獨立的 [OkHttpClient]（不掛載本 Authenticator），
 * 避免 refresh 端點本身失敗時觸發遞迴刷新。
 */
package com.frauddetector.network

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.frauddetector.ui.auth.LoginActivity
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class TokenAuthenticator(private val context: Context) : Authenticator {

    private val plainClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        // refresh 端點本身失敗時不要再嘗試刷新，避免無窮遞迴
        if (response.request.url.encodedPath.endsWith("/auth/refresh")) return null
        if (responseCount(response) >= 2) return null

        // 多支 API 同時 401 時（例如電話頁一次查好幾個號碼）一次只讓一個執行緒換發。
        // 沒有鎖的話，第一個換發成功後 refresh_token 已被輪替，其他執行緒拿舊的去換會拿到 401，
        // 進而把剛換好的權杖清掉、把使用者踢回登入頁。
        synchronized(LOCK) {
            val tokenManager = TokenManager(context)

            // 排隊期間別的執行緒已經換好了：直接用新的 access_token 重試，不必再換一次
            val sentToken = response.request.header("Authorization")?.removePrefix("Bearer ")
            val currentToken = tokenManager.accessToken
            if (!currentToken.isNullOrEmpty() && sentToken != null && currentToken != sentToken) {
                return response.request.newBuilder()
                    .header("Authorization", "Bearer $currentToken")
                    .build()
            }

            val refreshToken = tokenManager.refreshToken
            if (refreshToken.isNullOrEmpty()) return null
            return refresh(response, tokenManager, refreshToken)
        }
    }

    private fun refresh(response: Response, tokenManager: TokenManager, refreshToken: String): Request? {
        return try {
            val json = ApiClient.gson.toJson(RefreshTokenRequest(refreshToken))
            val req = Request.Builder()
                .url(ApiConfig.BASE_URL + "api/v1/auth/refresh")
                .post(json.toRequestBody("application/json".toMediaType()))
                .build()

            plainClient.newCall(req).execute().use { refreshResponse ->
                if (!refreshResponse.isSuccessful) {
                    if (refreshResponse.code == 401) {
                        tokenManager.clear()
                        goToLogin()
                    }
                    return null
                }
                val body = refreshResponse.body?.string() ?: return null
                val newTokens = ApiClient.gson.fromJson(body, TokenResponse::class.java)
                tokenManager.saveTokens(newTokens.accessToken, newTokens.refreshToken)

                response.request.newBuilder()
                    .header("Authorization", "Bearer ${newTokens.accessToken}")
                    .build()
            }
        } catch (e: Exception) {
            Log.e("TokenAuthenticator", "Token refresh failed", e)
            null
        }
    }

    /**
     * 登入已失效（refresh_token 也被拒）時立刻帶使用者回登入頁。
     * 以前只清掉本機權杖、畫面留在原地，App 會繼續顯示快取資料看起來一切正常，
     * 但之後每支 API 都失敗，要等使用者自己重開 App 才會看到登入頁（2026-12-02 實測）。
     */
    private fun goToLogin() {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, "登入已過期，請重新登入", Toast.LENGTH_LONG).show()
            val intent = Intent(context, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            context.startActivity(intent)
        }
    }

    companion object {
        private val LOCK = Any()
    }

    private fun responseCount(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }
}
