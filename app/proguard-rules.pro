# 本项目零第三方依赖，release 目前也不需要混淆（minifyEnabled false）。
# 保留这个文件是为了 build.gradle 里的 proguardFiles 引用不至于悬空。
# 真要开混淆时，无障碍服务的类名被系统按 manifest 里的全限定名实例化，
# 必须 keep，否则服务会连不上：
-keep class com.shengxi.touchpad.PadAccessibilityService { *; }
-keep class com.shengxi.touchpad.CursorOverlayService { *; }
