plugins {
    id("dev.brahmkshatriya.echo.wasm") version "1.0.0"
}

echoExtensionRepo {
    packageId = "dev.brahmkshatriya.echo.extension.soundcloud"
    version = "1.0.1"
    versionCode = 101
    minEchoVersion = "0.1.0"
    author("Shivam", "https://github.com/brahmkshatriya")
    repoUrl = "https://github.com/brahmkshatriya/echo-soundcloud"
    license = "GPL-3.0"

    extension("soundcloud") {
        name = "SoundCloud"
        description = "Stream music, tracks, playlists, and radio from SoundCloud"
        icon = "icon.png"
        tags("music", "streaming", "soundcloud")
        permissions {
            http("soundcloud.com", "*.soundcloud.com", "sndcdn.com", "*.sndcdn.com")
            storage()
            credentials()
            webView(
                "soundcloud.com",
                "*.soundcloud.com",
                "captcha-delivery.com",
                "*.captcha-delivery.com",
                "datado.me",
                "*.datado.me",
            )
        }
        links {
            https("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com", "on.soundcloud.com")
            http("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com", "on.soundcloud.com")
            custom("soundcloud")
        }
    }
}
