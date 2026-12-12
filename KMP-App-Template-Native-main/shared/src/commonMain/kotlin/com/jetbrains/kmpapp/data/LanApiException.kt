package com.jetbrains.kmpapp.data

/**
 * 服务端接口返回非 2xx 状态时抛出的异常。
 *
 * 保留 HTTP 状态码是为了让界面能区分“网络不可达”和“授权已失效”：
 * 401 表示 token 无效并触发重新配对；403 只表示当前客户端或共享目录权限不足。
 */
class LanApiException(
    val statusCode: Int,
    message: String,
) : IllegalStateException(message) {
    val isAuthorizationFailure: Boolean
        get() = statusCode == 401

    val isPermissionDenied: Boolean
        get() = statusCode == 403
}
