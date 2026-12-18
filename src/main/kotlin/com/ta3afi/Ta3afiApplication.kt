package com.ta3afi

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication

@SpringBootApplication
@ConfigurationPropertiesScan
class Ta3afiApplication

fun main(args: Array<String>) {
    runApplication<Ta3afiApplication>(*args)
}
