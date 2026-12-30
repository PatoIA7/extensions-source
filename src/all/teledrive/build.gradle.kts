import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "TeleDrive"
    versionCode = 10
    contentWarning = ContentWarning.NSFW

    source {
        lang = "all"
        baseUrl = "https://api.telegram.org"
    }
}
