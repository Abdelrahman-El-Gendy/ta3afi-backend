package com.ta3afi.common.web

import org.springframework.context.MessageSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.support.ReloadableResourceBundleMessageSource
import org.springframework.web.servlet.LocaleResolver
import org.springframework.web.servlet.i18n.AcceptHeaderLocaleResolver
import java.util.Locale

/** Localization: Arabic and English, chosen by the Accept-Language header. Arabic is the default. */
@Configuration
class WebConfig {

    @Bean
    fun localeResolver(): LocaleResolver = AcceptHeaderLocaleResolver().apply {
        setSupportedLocales(listOf(Locale.forLanguageTag("ar"), Locale.ENGLISH))
        setDefaultLocale(Locale.forLanguageTag("ar"))
    }

    @Bean
    fun messageSource(): MessageSource = ReloadableResourceBundleMessageSource().apply {
        setBasename("classpath:messages")
        setDefaultEncoding("UTF-8")
        setFallbackToSystemLocale(false)
        setUseCodeAsDefaultMessage(false)
    }
}
