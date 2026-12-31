package com.zentv.app

/**
 * ZenTV 精选的 Kubai 线性功能图标（24×24 网格，2px 常规圆润线条，含原版阻尼弹簧动效）。
 *
 * 所有矢量路径与动效参数均取自 Kubai 线性图标库（常规线宽 2），按需内置 17 个应用实际用到的图标，
 * 零外部资源文件、零反射开销。
 */
internal object KubaiIcons {

    /** 频道收藏星标 & 空收藏状态（未收藏线性 / 已收藏实心，收藏时旋 72° 弹性回弹） */
    val STAR = KubaiIconSpec(
        name = "star",
        layers = listOf(
            KubaiLayerSpec(
                key = "star",
                kind = KubaiLayerKind.SHELL,
                pathData = "M9.511 4.745C10.539 2.981 11.08 2.051 12 2.051C12.92 2.051 13.461 2.981 14.489 4.745" +
                    "L15.464 6.42C15.613 6.675 15.719 6.858 15.873 6.97C16.026 7.081 16.233 7.126 16.521 7.188" +
                    "L18.416 7.599C20.411 8.031 21.463 8.258 21.747 9.133C22.031 10.008 21.314 10.81 19.954 12.332" +
                    "L18.663 13.778C18.466 13.998 18.325 14.156 18.266 14.336C18.208 14.516 18.229 14.727 18.259 15.02" +
                    "L18.454 16.949C18.66 18.98 18.768 20.051 18.024 20.591C17.28 21.132 16.295 20.698 14.427 19.875" +
                    "L12.653 19.093C12.384 18.974 12.19 18.889 12 18.889C11.81 18.889 11.616 18.974 11.347 19.093" +
                    "L9.573 19.875C7.705 20.698 6.72 21.132 5.976 20.591C5.232 20.051 5.34 18.98 5.546 16.949" +
                    "L5.741 15.02C5.771 14.727 5.792 14.516 5.734 14.336C5.675 14.156 5.534 13.998 5.337 13.778" +
                    "L4.046 12.332C2.686 10.81 1.969 10.008 2.253 9.133C2.537 8.258 3.589 8.031 5.584 7.599" +
                    "L7.479 7.188C7.767 7.126 7.974 7.081 8.127 6.97C8.281 6.858 8.387 6.675 8.536 6.42Z",
            ),
        ),
        fx = listOf(
            KubaiEffect.Rotate(deg = 72f, ox = 12f, oy = 12.3f),
            KubaiEffect.Keys(ox = 12f, oy = 12.3f, s = floatArrayOf(0.84f, 1.04f)),
        ),
        enter = listOf(
            KubaiEffect.From(ox = 12f, oy = 12.3f, s = 0.55f, r = -72f, hz = 1.9f, z = 0.5f),
        ),
    )

    /** 手机全屏顶栏左上角菜单（点击呼出选台栏时上下横线微弹舒展） */
    val MENU = KubaiIconSpec(
        name = "menu",
        layers = listOf(
            KubaiLayerSpec(key = "l0", kind = KubaiLayerKind.LINE, pathData = "M3 5L21 5"),
            KubaiLayerSpec(key = "l1", kind = KubaiLayerKind.LINE, pathData = "M3 12L21 12"),
            KubaiLayerSpec(key = "l2", kind = KubaiLayerKind.LINE, pathData = "M3 19L21 19"),
        ),
        fx = listOf(
            KubaiEffect.Keys(targets = listOf("l0"), y = floatArrayOf(-1.2f, 0.2f)),
            KubaiEffect.Keys(targets = listOf("l2"), y = floatArrayOf(1.2f, -0.2f)),
        ),
    )

    /** 节目单翻到上一天（向左轻推回弹） */
    val CHEVRON_LEFT = KubaiIconSpec(
        name = "chevron-left",
        layers = listOf(
            KubaiLayerSpec(key = "chev", kind = KubaiLayerKind.LINE, pathData = "M16 4L8 12L16 20"),
        ),
        fx = listOf(
            KubaiEffect.Keys(x = floatArrayOf(-1.6f, 0.3f)),
        ),
    )

    /** 节目单翻到下一天（向右轻推回弹） */
    val CHEVRON_RIGHT = KubaiIconSpec(
        name = "chevron-right",
        layers = listOf(
            KubaiLayerSpec(key = "chev", kind = KubaiLayerKind.LINE, pathData = "M8 20L16 12L8 4"),
        ),
        fx = listOf(
            KubaiEffect.Keys(x = floatArrayOf(1.6f, -0.3f)),
        ),
    )

    /** 设置 · 画质（HD 逐笔顺滑绘出） */
    val HD = KubaiIconSpec(
        name = "hd",
        layers = listOf(
            KubaiLayerSpec(
                key = "frame",
                kind = KubaiLayerKind.SHELL,
                pathData = "M2 9.85C2 7.435 2 5.904 2.952 4.952C3.904 4 5.435 4 7.85 4L16.15 4" +
                    "C18.565 4 20.096 4 21.048 4.952C22 5.904 22 7.435 22 9.85L22 14.15" +
                    "C22 16.565 22 18.096 21.048 19.048C20.096 20 18.565 20 16.15 20L7.85 20" +
                    "C5.435 20 3.904 20 2.952 19.048C2 18.096 2 16.565 2 14.15Z",
            ),
            KubaiLayerSpec(key = "h1", kind = KubaiLayerKind.LINE, pathData = "M6 8L6 16"),
            KubaiLayerSpec(key = "h2", kind = KubaiLayerKind.LINE, pathData = "M6 12L10 12"),
            KubaiLayerSpec(key = "h3", kind = KubaiLayerKind.LINE, pathData = "M10 8L10 16"),
            KubaiLayerSpec(key = "d", kind = KubaiLayerKind.LINE, pathData = "M14 8H14.5A3.5 4 0 0 1 14.5 16H14Z"),
        ),
        fx = listOf(
            KubaiEffect.Draw(targets = listOf("h1", "h2", "h3", "d"), staggerMs = 110),
        ),
    )

    /** 设置 · 解码方式（芯片核心双拍轻搏动） */
    val CPU = KubaiIconSpec(
        name = "cpu",
        layers = listOf(
            KubaiLayerSpec(
                key = "pins",
                kind = KubaiLayerKind.LINE,
                pathData = "M9 2L9 5M9 22L9 19M2 9L5 9M22 9L19 9M15 2L15 5M15 22L15 19M2 15L5 15M22 15L19 15",
            ),
            KubaiLayerSpec(
                key = "chip",
                kind = KubaiLayerKind.SHELL,
                pathData = "M5 10.4C5 8.171 5 6.757 5.879 5.879C6.757 5 8.171 5 10.4 5L13.6 5" +
                    "C15.829 5 17.243 5 18.121 5.879C19 6.757 19 8.171 19 10.4L19 13.6" +
                    "C19 15.829 19 17.243 18.121 18.121C17.243 19 15.829 19 13.6 19L10.4 19" +
                    "C8.171 19 6.757 19 5.879 18.121C5 17.243 5 15.829 5 13.6Z",
            ),
            KubaiLayerSpec(
                key = "core",
                kind = KubaiLayerKind.SHELL,
                pathData = "M9 10.35C9 9.793 9 9.439 9.22 9.22C9.439 9 9.793 9 10.35 9L13.65 9" +
                    "C14.207 9 14.561 9 14.78 9.22C15 9.439 15 9.793 15 10.35L15 13.65" +
                    "C15 14.207 15 14.561 14.78 14.78C14.561 15 14.207 15 13.65 15L10.35 15" +
                    "C9.793 15 9.439 15 9.22 14.78C9 14.561 9 14.207 9 13.65Z",
            ),
        ),
        fx = listOf(
            KubaiEffect.Beat(targets = listOf("core"), ox = 12f, oy = 12f, amp = 0.16f),
        ),
    )

    /** 设置 · 画面比例（左上与右下折角对向伸缩回弹） */
    val ASPECT_RATIO = KubaiIconSpec(
        name = "aspect-ratio",
        layers = listOf(
            KubaiLayerSpec(
                key = "frame",
                kind = KubaiLayerKind.SHELL,
                pathData = "M2 10.3C2 7.7 2 6.05 3.025 5.025C4.05 4 5.7 4 8.3 4L15.7 4" +
                    "C18.3 4 19.95 4 20.975 5.025C22 6.05 22 7.7 22 10.3L22 13.7" +
                    "C22 16.3 22 17.95 20.975 18.975C19.95 20 18.3 20 15.7 20L8.3 20" +
                    "C5.7 20 4.05 20 3.025 18.975C2 17.95 2 16.3 2 13.7Z",
            ),
            KubaiLayerSpec(
                key = "tl",
                kind = KubaiLayerKind.LINE,
                pathData = "M6 11.5L6 9C6 8.735 6.105 8.48 6.293 8.293C6.48 8.105 6.735 8 7 8L9.5 8",
            ),
            KubaiLayerSpec(
                key = "br",
                kind = KubaiLayerKind.LINE,
                pathData = "M18 12.5L18 15C18 15.265 17.895 15.52 17.707 15.707C17.52 15.895 17.265 16 17 16L14.5 16",
            ),
        ),
        fx = listOf(
            KubaiEffect.Keys(targets = listOf("tl"), x = floatArrayOf(1f, 0f), y = floatArrayOf(0.8f, 0f), durationMs = 320),
            KubaiEffect.Keys(targets = listOf("br"), x = floatArrayOf(-1f, 0f), y = floatArrayOf(-0.8f, 0f), durationMs = 320),
        ),
    )

    /** 设置 · 主题配色（外圈描边 + 实心明暗半月，旋转 360° 翻转） */
    val CONTRAST = KubaiIconSpec(
        name = "contrast",
        layers = listOf(
            KubaiLayerSpec(key = "ring", kind = KubaiLayerKind.SHELL, pathData = "M2 12A10 10 0 1 1 22 12A10 10 0 1 1 2 12Z"),
            KubaiLayerSpec(key = "half", kind = KubaiLayerKind.SOLID, pathData = "M12 6A6 6 0 0 1 12 18Z"),
        ),
        fx = listOf(
            KubaiEffect.Rotate(targets = listOf("half"), deg = 360f, ox = 12f, oy = 12f),
        ),
    )

    /** 设置 · 时间显示（分针优雅旋转一圈） */
    val CLOCK = KubaiIconSpec(
        name = "clock",
        layers = listOf(
            KubaiLayerSpec(key = "face", kind = KubaiLayerKind.SHELL, pathData = "M2 12A10 10 0 1 1 22 12A10 10 0 1 1 2 12Z"),
            KubaiLayerSpec(key = "min", kind = KubaiLayerKind.LINE, pathData = "M12 12L12 6.25"),
            KubaiLayerSpec(key = "hour", kind = KubaiLayerKind.LINE, pathData = "M12 12L16.5 12"),
        ),
        fx = listOf(
            KubaiEffect.Rotate(targets = listOf("min"), deg = 360f, ox = 12f, oy = 12f),
        ),
    )

    /** 设置 · 网速显示（仪表指针摆起 70° 再轻弹回位） */
    val GAUGE = KubaiIconSpec(
        name = "gauge",
        layers = listOf(
            KubaiLayerSpec(key = "dial", kind = KubaiLayerKind.LINE, pathData = "M3.808 19.736A10 10 0 1 1 20.192 19.736"),
            KubaiLayerSpec(key = "needle", kind = KubaiLayerKind.LINE, pathData = "M12 14L7.985 9.541"),
            KubaiLayerSpec(key = "hub", kind = KubaiLayerKind.SOLID, pathData = "M10 14A2 2 0 1 1 14 14A2 2 0 1 1 10 14Z"),
        ),
        fx = listOf(
            KubaiEffect.Keys(targets = listOf("needle"), ox = 12f, oy = 14f, r = floatArrayOf(70f, 0f), durationMs = 640),
        ),
    )

    /** 设置 · 开机自启（电源圆环与竖杠顺次绘出） */
    val POWER = KubaiIconSpec(
        name = "power",
        layers = listOf(
            KubaiLayerSpec(key = "ring", kind = KubaiLayerKind.LINE, pathData = "M17.736 3.808A10 10 0 1 1 6.264 3.808"),
            KubaiLayerSpec(key = "stem", kind = KubaiLayerKind.LINE, pathData = "M12 2.25L12 10.35"),
        ),
        fx = listOf(
            KubaiEffect.Draw(targets = listOf("ring", "stem")),
        ),
    )

    /** 设置 · 版本更新（下载箭头向下绘出） */
    val DOWNLOAD = KubaiIconSpec(
        name = "download",
        layers = listOf(
            KubaiLayerSpec(
                key = "tray",
                kind = KubaiLayerKind.LINE,
                pathData = "M3 14L3 15C3 16.591 3.632 18.117 4.757 19.243C5.883 20.368 7.409 21 9 21L15 21" +
                    "C16.591 21 18.117 20.368 19.243 19.243C20.368 18.117 21 16.591 21 15L21 14",
            ),
            KubaiLayerSpec(key = "shaft", kind = KubaiLayerKind.LINE, pathData = "M12 3L12 16.2"),
            KubaiLayerSpec(key = "head", kind = KubaiLayerKind.LINE, pathData = "M6.5 10.7L12 16.2L17.5 10.7"),
        ),
        fx = listOf(
            KubaiEffect.Draw(targets = listOf("shaft", "head")),
        ),
    )

    /** 节目单 · 暂不支持回看（右下角叉徽标绕自身中心优雅旋转 90°） */
    val CALENDAR_X = KubaiIconSpec(
        name = "calendar-x",
        layers = listOf(
            KubaiLayerSpec(
                key = "box",
                kind = KubaiLayerKind.LINE,
                pathData = "M10.2 21C7.228 21 5.343 21 4.172 19.828C3 18.657 3 16.772 3 13.8L3 10.2" +
                    "C3 7.228 3 5.343 4.172 4.172C5.343 3 7.228 3 10.2 3L13.8 3" +
                    "C16.772 3 18.657 3 19.828 4.172C21 5.343 21 7.228 21 10.2",
            ),
            KubaiLayerSpec(key = "band", kind = KubaiLayerKind.LINE, pathData = "M4 8L20 8"),
            KubaiLayerSpec(key = "d0", kind = KubaiLayerKind.SOLID, pathData = "M6.38 12.293A1.12 1.12 0 1 1 8.62 12.293A1.12 1.12 0 1 1 6.38 12.293Z"),
            KubaiLayerSpec(key = "d3", kind = KubaiLayerKind.SOLID, pathData = "M6.38 16.707A1.12 1.12 0 1 1 8.62 16.707A1.12 1.12 0 1 1 6.38 16.707Z"),
            KubaiLayerSpec(key = "badge", kind = KubaiLayerKind.LINE, pathData = "M15.58 15.58L20.42 20.42M20.42 15.58L15.58 20.42"),
        ),
        fx = listOf(
            KubaiEffect.Rotate(targets = listOf("badge"), deg = 90f, ox = 18f, oy = 18f),
        ),
    )

    /** 节目单 · 加载失败（感叹号轻抖提醒） */
    val CIRCLE_ALERT = KubaiIconSpec(
        name = "circle-alert",
        layers = listOf(
            KubaiLayerSpec(key = "ring", kind = KubaiLayerKind.SHELL, pathData = "M2 12A10 10 0 1 1 22 12A10 10 0 1 1 2 12Z"),
            KubaiLayerSpec(key = "stem", kind = KubaiLayerKind.LINE, pathData = "M12 6.25L12 12.75"),
            KubaiLayerSpec(key = "dot", kind = KubaiLayerKind.SOLID, pathData = "M10.4 17A1.6 1.6 0 1 1 13.6 17A1.6 1.6 0 1 1 10.4 17Z"),
        ),
        fx = listOf(
            KubaiEffect.Shake(targets = listOf("stem", "dot"), x = 0.8f),
        ),
    )

    /** 节目单 · 正在获取（6 个日期方点依次循环渐亮） */
    val CALENDAR_DAYS = KubaiIconSpec(
        name = "calendar-days",
        layers = listOf(
            KubaiLayerSpec(
                key = "box",
                kind = KubaiLayerKind.SHELL,
                pathData = "M3 10.2C3 7.228 3 5.343 4.172 4.172C5.343 3 7.228 3 10.2 3L13.8 3" +
                    "C16.772 3 18.657 3 19.828 4.172C21 5.343 21 7.228 21 10.2L21 13.8" +
                    "C21 16.772 21 18.657 19.828 19.828C18.657 21 16.772 21 13.8 21L10.2 21" +
                    "C7.228 21 5.343 21 4.172 19.828C3 18.657 3 16.772 3 13.8Z",
            ),
            KubaiLayerSpec(key = "band", kind = KubaiLayerKind.LINE, pathData = "M4 8L20 8"),
            KubaiLayerSpec(
                key = "d0",
                kind = KubaiLayerKind.SOLID,
                pathData = "M6 11.9C6 11.528 6 11.293 6.146 11.146C6.293 11 6.529 11 6.9 11L7.1 11" +
                    "C7.471 11 7.707 11 7.854 11.146C8 11.293 8 11.528 8 11.9L8 12.1" +
                    "C8 12.472 8 12.707 7.854 12.854C7.707 13 7.471 13 7.1 13L6.9 13" +
                    "C6.529 13 6.293 13 6.146 12.854C6 12.707 6 12.472 6 12.1Z",
            ),
            KubaiLayerSpec(
                key = "d1",
                kind = KubaiLayerKind.SOLID,
                pathData = "M11 11.9C11 11.528 11 11.293 11.146 11.146C11.293 11 11.528 11 11.9 11L12.1 11" +
                    "C12.472 11 12.707 11 12.854 11.146C13 11.293 13 11.528 13 11.9L13 12.1" +
                    "C13 12.472 13 12.707 12.854 12.854C12.707 13 12.472 13 12.1 13L11.9 13" +
                    "C11.528 13 11.293 13 11.146 12.854C11 12.707 11 12.472 11 12.1Z",
            ),
            KubaiLayerSpec(
                key = "d2",
                kind = KubaiLayerKind.SOLID,
                pathData = "M16 11.9C16 11.528 16 11.293 16.146 11.146C16.293 11 16.529 11 16.9 11L17.1 11" +
                    "C17.471 11 17.707 11 17.854 11.146C18 11.293 18 11.528 18 11.9L18 12.1" +
                    "C18 12.472 18 12.707 17.854 12.854C17.707 13 17.471 13 17.1 13L16.9 13" +
                    "C16.529 13 16.293 13 16.146 12.854C16 12.707 16 12.472 16 12.1Z",
            ),
            KubaiLayerSpec(
                key = "d3",
                kind = KubaiLayerKind.SOLID,
                pathData = "M6 15.9C6 15.528 6 15.293 6.146 15.146C6.293 15 6.529 15 6.9 15L7.1 15" +
                    "C7.471 15 7.707 15 7.854 15.146C8 15.293 8 15.528 8 15.9L8 16.1" +
                    "C8 16.471 8 16.707 7.854 16.854C7.707 17 7.471 17 7.1 17L6.9 17" +
                    "C6.529 17 6.293 17 6.146 16.854C6 16.707 6 16.471 6 16.1Z",
            ),
            KubaiLayerSpec(
                key = "d4",
                kind = KubaiLayerKind.SOLID,
                pathData = "M11 15.9C11 15.528 11 15.293 11.146 15.146C11.293 15 11.528 15 11.9 15L12.1 15" +
                    "C12.472 15 12.707 15 12.854 15.146C13 15.293 13 15.528 13 15.9L13 16.1" +
                    "C13 16.471 13 16.707 12.854 16.854C12.707 17 12.472 17 12.1 17L11.9 17" +
                    "C11.528 17 11.293 17 11.146 16.854C11 16.707 11 16.471 11 16.1Z",
            ),
            KubaiLayerSpec(
                key = "d5",
                kind = KubaiLayerKind.SOLID,
                pathData = "M16 15.9C16 15.528 16 15.293 16.146 15.146C16.293 15 16.529 15 16.9 15L17.1 15" +
                    "C17.471 15 17.707 15 17.854 15.146C18 15.293 18 15.528 18 15.9L18 16.1" +
                    "C18 16.471 18 16.707 17.854 16.854C17.707 17 17.471 17 17.1 17L16.9 17" +
                    "C16.529 17 16.293 17 16.146 16.854C16 16.707 16 16.471 16 16.1Z",
            ),
        ),
        fx = listOf(
            KubaiEffect.Variable(targets = listOf("d0", "d1", "d2", "d3", "d4", "d5"), stepMs = 110, loop = true),
        ),
    )

    /** 底部状态胶囊 · 播放已暂停（双圆角竖杠依次轻缩回弹） */
    val PAUSE = KubaiIconSpec(
        name = "pause",
        layers = listOf(
            KubaiLayerSpec(
                key = "p1",
                kind = KubaiLayerKind.SHELL,
                pathData = "M4 5.5C4 4.85 4 4.025 4.513 3.513C5.025 3 5.85 3 6.5 3L6.5 3" +
                    "C7.15 3 7.975 3 8.487 3.513C9 4.025 9 4.85 9 5.5L9 18.5" +
                    "C9 19.15 9 19.975 8.487 20.487C7.975 21 7.15 21 6.5 21L6.5 21" +
                    "C5.85 21 5.025 21 4.513 20.487C4 19.975 4 19.15 4 18.5Z",
            ),
            KubaiLayerSpec(
                key = "p2",
                kind = KubaiLayerKind.SHELL,
                pathData = "M15 5.5C15 4.85 15 4.025 15.513 3.513C16.025 3 16.85 3 17.5 3L17.5 3" +
                    "C18.15 3 18.975 3 19.487 3.513C20 4.025 20 4.85 20 5.5L20 18.5" +
                    "C20 19.15 20 19.975 19.487 20.487C18.975 21 18.15 21 17.5 21L17.5 21" +
                    "C16.85 21 16.025 21 15.513 20.487C15 19.975 15 19.15 15 18.5Z",
            ),
        ),
        fx = listOf(
            KubaiEffect.Keys(targets = listOf("p1", "p2"), ox = 12f, oy = 12f, sy = floatArrayOf(0.8f), durationMs = 420, by = true),
        ),
    )

    /** 底部状态胶囊 · 网络较慢缓冲中（8 道放射线顺时针依次循环点亮） */
    val LOADER = KubaiIconSpec(
        name = "loader",
        layers = listOf(
            KubaiLayerSpec(key = "r0", kind = KubaiLayerKind.LINE, pathData = "M12 6.25L12 2"),
            KubaiLayerSpec(key = "r1", kind = KubaiLayerKind.LINE, pathData = "M16.066 7.934L19.071 4.929"),
            KubaiLayerSpec(key = "r2", kind = KubaiLayerKind.LINE, pathData = "M17.75 12L22 12"),
            KubaiLayerSpec(key = "r3", kind = KubaiLayerKind.LINE, pathData = "M16.066 16.066L19.071 19.071"),
            KubaiLayerSpec(key = "r4", kind = KubaiLayerKind.LINE, pathData = "M12 17.75L12 22"),
            KubaiLayerSpec(key = "r5", kind = KubaiLayerKind.LINE, pathData = "M7.934 16.066L4.929 19.071"),
            KubaiLayerSpec(key = "r6", kind = KubaiLayerKind.LINE, pathData = "M6.25 12L2 12"),
            KubaiLayerSpec(key = "r7", kind = KubaiLayerKind.LINE, pathData = "M7.934 7.934L4.929 4.929"),
        ),
        fx = listOf(
            KubaiEffect.Variable(
                targets = listOf("r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7"),
                iterative = true,
                stepMs = 90,
                loop = true,
            ),
        ),
    )

    /** 亮度/音量 HUD 共用的 Kubai 圆润喇叭机身路径（24×24 网格） */
    const val VOLUME_SPEAKER_PATH =
        "M2 9.723C2 9.508 2 8.613 2.556 8.056C3.113 7.5 4.008 7.5 4.223 7.5L4.223 7.5" +
            "C4.25 7.5 4.377 7.5 4.484 7.458C4.59 7.416 4.683 7.329 4.702 7.311L5.063 6.974" +
            "C6.688 5.458 7.436 4.76 8.218 5.099C9 5.439 9 6.462 9 8.685L9 15.315" +
            "C9 17.538 9 18.561 8.218 18.901C7.436 19.24 6.688 18.542 5.063 17.026L4.702 16.689" +
            "C4.683 16.671 4.59 16.584 4.484 16.542C4.377 16.5 4.25 16.5 4.223 16.5L4.223 16.5" +
            "C4.008 16.5 3.113 16.5 2.556 15.944C2 15.387 2 14.492 2 14.277Z"

    /** 全部内置图标列表，供单元测试统一校验路径与动效完整性。 */
    val ALL: List<KubaiIconSpec> = listOf(
        STAR,
        MENU,
        CHEVRON_LEFT,
        CHEVRON_RIGHT,
        HD,
        CPU,
        ASPECT_RATIO,
        CONTRAST,
        CLOCK,
        GAUGE,
        POWER,
        DOWNLOAD,
        CALENDAR_X,
        CIRCLE_ALERT,
        CALENDAR_DAYS,
        PAUSE,
        LOADER,
    )
}
