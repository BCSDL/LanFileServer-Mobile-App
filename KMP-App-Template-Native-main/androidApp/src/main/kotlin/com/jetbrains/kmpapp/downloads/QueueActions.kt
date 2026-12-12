package com.jetbrains.kmpapp.downloads

internal enum class QueueDirection(val label: String) { All("全部方向"), Up("上传"), Down("下载") }
internal enum class QueueStatus(val label: String) {
    All("全部状态"), Active("进行中或待传"), Paused("已暂停"), Failed("失败"), Done("已完成")
}

internal fun Transfer.matches(direction: QueueDirection, status: QueueStatus): Boolean =
    (direction == QueueDirection.All || upload == (direction == QueueDirection.Up)) && when (status) {
        QueueStatus.All -> true
        QueueStatus.Active -> active
        QueueStatus.Paused -> stage == Stage.Paused
        QueueStatus.Failed -> stage == Stage.Failed
        QueueStatus.Done -> stage == Stage.Done
    }

internal enum class QueueAction(val label: String) {
    Pause("暂停"), Resume("继续"), Retry("重试失败项");

    fun accepts(task: Transfer): Boolean = when (this) {
        Pause -> task.active
        Resume -> task.stage == Stage.Paused
        Retry -> task.stage == Stage.Failed
    }

    fun apply(task: Transfer): Transfer = if (!accepts(task)) task else when (this) {
        Pause -> task.copy(stage = Stage.Paused, message = "已暂停")
        Resume, Retry -> task.copy(stage = Stage.Queued, failures = 0, message = "")
    }
}
