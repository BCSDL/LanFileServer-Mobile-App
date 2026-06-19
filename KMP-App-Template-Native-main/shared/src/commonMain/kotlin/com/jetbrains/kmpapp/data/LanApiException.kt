package com.jetbrains.kmpapp.data

/**
 * 服务端接口返回非 2xx 状态时抛出的异常。
 *
 * 保留 HTTP 状态码是为了让界面能区分“网络不可达”和“授权已失效”：
 * 401/403 会触发重新配对提示，普通 5xx 或连接错误则只显示操作失败。
 */
class LanApiException(
    val statusCode: Int,
    message: String,
) : IllegalStateException(message) {
    val isAuthorizationFailure: Boolean
        get() = statusCode == 401 || statusCode == 403
}
