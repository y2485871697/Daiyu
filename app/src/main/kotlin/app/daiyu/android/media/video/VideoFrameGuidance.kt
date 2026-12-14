package app.daiyu.android.media.video

/** Shared by the local video manifest and the single-PNG reader. */
internal const val VIDEO_FRAME_GUIDANCE =
    "概览视频时，默认先在 Linux 将同一视频的抽帧按时间顺序每 4～6 帧拼成一张 PNG，" +
        "从左到右、从上到下排列，每格标注原视频时间戳，不足一组按实际帧数拼。" +
        "每张拼图只调用一次 read_image，不要再逐张读取已拼入的全部帧。" +
        "用户指定时刻、需辨认小字或核对快速变化时，按需加密抽帧或单独查看关键帧。" +
        "读取前检查每张 PNG（含整张拼图）不超过 128 KiB；超限时优先拆成更小的组，必要时缩小单帧尺寸。"
