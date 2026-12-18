package io.github.silbaram.prism.api.security

import io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.web.filter.OncePerRequestFilter
import java.security.MessageDigest

@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class ApiSecurityConfiguration {
    @Bean fun apiUsers() = org.springframework.security.provisioning.InMemoryUserDetailsManager()
    @Bean fun apiSecurity(http: HttpSecurity, @Value("\${prism.api.keys:}") configuredKeys: String,
                         @Value("\${prism.monitoring.keys:}") monitoringKeys: String = "",
                         @Value("\${prism.api.config-keys:}") configKeys: String = "",
                         @Value("\${prism.api.event-keys:}") eventKeys: String = "",
                         project: ProjectScope = ProjectScope()): SecurityFilterChain {
        val seen = mutableSetOf<String>()
        val credentials = buildList {
            fun register(values: String, purpose: String, role: String) {
                if (values.isEmpty()) return
                for (value in values.split(',')) {
                    val token = value.trim()
                    require(token.length in 32..512 && token.all { it.code in 33..126 } &&
                        project.accepts(token, purpose) && seen.add(token)) {
                        "Check project, purpose, length and uniqueness of Prism API keys"
                    }
                    add(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()) to SimpleGrantedAuthority(role))
                }
            }
            register(configuredKeys, "sdk", "ROLE_SDK")
            register(configKeys, "config", "ROLE_CONFIG")
            register(eventKeys, "events", "ROLE_EVENTS")
            require(isNotEmpty()) { "Configure a Prism SDK, config or event key" }
            register(monitoringKeys, "monitor", "ROLE_MONITOR")
        }
        val filter = object : OncePerRequestFilter() {
            override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
                val supplied = request.getHeader("X-Prism-Api-Key")
                if (supplied != null && supplied.length in 32..512 && request.getHeaders("X-Prism-Api-Key").toList().size == 1) {
                    val digest = MessageDigest.getInstance("SHA-256").digest(supplied.toByteArray(Charsets.UTF_8))
                    val internal = request.servletPath.startsWith("/api/internal/")
                    val authorities = credentials.mapNotNull { (expected, authority) ->
                        authority.takeIf { MessageDigest.isEqual(expected, digest) && internal == (it.authority == "ROLE_MONITOR") }
                    }
                    if (authorities.isNotEmpty()) {
                        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(
                            authorities.single().authority, null, authorities)
                    }
                }
                chain.doFilter(request, response)
            }
        }
        http.csrf { it.disable() }.sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .requestCache { it.disable() }
            .authorizeHttpRequests { it.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC).permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET, "/livez", "/readyz").permitAll()
                .requestMatchers("/error").permitAll().requestMatchers("/api/internal/**").hasRole("MONITOR")
                .requestMatchers(org.springframework.http.HttpMethod.GET, "/v1/config", "/v1/config/stream")
                    .hasAnyRole("SDK", "CONFIG")
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/v1/events", "/v1/features/exposures",
                    "/v1/features/conversions").hasAnyRole("SDK", "EVENTS")
                .anyRequest().hasRole("SDK") }
            .exceptionHandling { it.authenticationEntryPoint { _, response, _ -> response.sendError(401) } }
            .addFilterBefore(filter, UsernamePasswordAuthenticationFilter::class.java)
        return http.build()
    }
}
