import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "ONF Hentai"
    versionCode = 1
    contentWarning = ContentWarning.NSFW

    source {
        lang = "es"
        baseUrl = "https://onfhentai.com"
    }

    deeplink {
        host("onfhentai.com")
        host("www.onfhentai.com")
        path("/manga/..*")
        path("/lector/..*")
    }
}
