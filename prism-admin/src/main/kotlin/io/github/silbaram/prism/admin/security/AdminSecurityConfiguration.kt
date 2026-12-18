package io.github.silbaram.prism.admin.security

import io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope
import org.springframework.beans.factory.annotation.Value
import org.springframework.security.web.access.intercept.AuthorizationFilter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.core.userdetails.User
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.provisioning.InMemoryUserDetailsManager
import org.springframework.security.web.SecurityFilterChain

@Configuration
class AdminSecurityConfiguration {
    @Bean fun passwordEncoder() = BCryptPasswordEncoder()

    @Bean fun bootstrap(
        @Value("\${prism.admin.username:}") username: String,
        @Value("\${prism.admin.password-hash:}") passwordHash: String,
        @Value("\${prism.admin.viewer-username:}") viewer: String,
        @Value("\${prism.admin.viewer-password-hash:}") viewerHash: String,
        @Value("\${prism.admin.binding:}") binding: String,
        project: ProjectScope, deployment: AdminDeployment
    ): BootstrapAccounts {
        require(binding == project.binding) { "Admin credentials belong to a different project or installation" }
        return BootstrapAccounts(users(username, passwordHash, viewer, viewerHash, deployment),
            listOf(username, viewer, deployment.approverUsername).filter { it.isNotEmpty() })
    }

    fun users(username: String, passwordHash: String, viewer: String, viewerHash: String,
              deployment: AdminDeployment): InMemoryUserDetailsManager {
        fun user(name: String, hash: String, role: String) = run {
            require(name.isNotBlank() && name.length <= 100 &&
                hash.matches(Regex("\\$2[aby]\\$(0[4-9]|[12][0-9]|3[01])\\$[./A-Za-z0-9]{53}"))) {
                "Configure an admin username and BCrypt password hash via PRISM_ADMIN_USERNAME / PRISM_ADMIN_PASSWORD_HASH"
            }
            User.withUsername(name).password(hash).roles(role).build()
        }
        val users = mutableListOf(user(username, passwordHash, "ADMIN"))
        if (viewer.isNotEmpty() || viewerHash.isNotEmpty()) {
            require(!viewer.equals(username, true)) { "Viewer username must differ from administrator" }
            users.add(user(viewer, viewerHash, "VIEWER"))
        }
        if (deployment.production) {
            val name = deployment.approverUsername
            require(name.isNotBlank() && !name.equals(username, true) && !name.equals(viewer, true)) {
                "Production requires a distinct PRISM_ADMIN_APPROVER_USERNAME"
            }
            users.add(user(name, deployment.approverPasswordHash, "APPROVER"))
        }
        return InMemoryUserDetailsManager(users)
    }

    @Bean fun adminSecurity(http: HttpSecurity, directory: ProjectDirectory): SecurityFilterChain {
        http.addFilterBefore(MembershipFilter(directory), AuthorizationFilter::class.java)
        http.authorizeHttpRequests {
            it.requestMatchers("/login", "/error").permitAll()
                .requestMatchers(HttpMethod.GET, "/livez", "/readyz", "/css/admin.css", "/prism.svg",
                    "/webjars/bootstrap/5.3.8/css/bootstrap.min.css").permitAll()
                .requestMatchers("/admin/team", "/admin/team/**").hasAnyAuthority("MANAGE_TEAM", "MANAGE_REVIEWERS")
                .requestMatchers(HttpMethod.POST, "/admin/approvals/*/decision").hasRole("APPROVER")
                .requestMatchers(HttpMethod.GET, "/admin/approvals").hasAnyRole("ADMIN", "APPROVER")
                .requestMatchers("/admin/environments", "/admin/environments/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/admin/experiments/new", "/admin/experiments/*/edit",
                    "/admin/experiments/*/end", "/admin/experiments/*/preflight").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/admin/experiments/*/funnels/new", "/admin/experiments/*/funnels/*/edit",
                    "/admin/experiments/*/funnels/*/copy").hasRole("ADMIN")
                .requestMatchers("/admin/experiments/*/ledger", "/admin/experiments/*/ledger/**").hasRole("ADMIN")
                .requestMatchers("/admin/experiments/*/qa", "/admin/experiments/*/qa/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/**").hasAnyRole("ADMIN", "VIEWER", "APPROVER")
                .requestMatchers(HttpMethod.POST, "/admin/simulator/test").hasAnyRole("ADMIN", "VIEWER")
                .requestMatchers(HttpMethod.POST, "/logout").authenticated()
                .anyRequest().hasRole("ADMIN")
        }.formLogin {
            it.loginPage("/login").loginProcessingUrl("/login")
                .defaultSuccessUrl("/admin/experiments", true).permitAll()
        }
            .logout { it.logoutSuccessUrl("/login?logout") }
        // Session authentication retains CSRF protection, including form writes and logout.
        return http.build()
    }
}
