package io.github.silbaram.prism.admin.security

import io.github.silbaram.prism.infrastructure.persistence.jpa.config.ProjectScope
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ProjectMemberRepository
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.userdetails.*
import org.springframework.security.provisioning.InMemoryUserDetailsManager
import org.springframework.stereotype.Service
import org.springframework.web.filter.OncePerRequestFilter

class BootstrapAccounts(val users: InMemoryUserDetailsManager, val names: List<String>)

private class MemberPrincipal(user: String, hash: String, role: String, val binding: String,
    val id: Long, val memberVersion: Long, val teamVersion: Long) :
    User(user, hash, listOf(SimpleGrantedAuthority("ROLE_$role")))

@Service
class ProjectDirectory(private val accounts: BootstrapAccounts, private val members: ProjectMemberRepository,
                       private val project: ProjectScope) : UserDetailsService, SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        require(accounts.names.none { members.findByUsername(it.lowercase()) != null }) {
            "Deployment accounts cannot replace project members"
        }
    }

    override fun loadUserByUsername(username: String): UserDetails {
        if (accounts.users.userExists(username)) {
            val account = accounts.users.loadUserByUsername(username)
            val permission = when (account.authorities.single().authority) {
                "ROLE_ADMIN" -> "MANAGE_TEAM"
                "ROLE_APPROVER" -> "MANAGE_REVIEWERS"
                else -> return account
            }
            return User(account.username, account.password!!, account.authorities + SimpleGrantedAuthority(permission))
        }
        val login = username.lowercase()
        val member = members.findByUsername(login)?.takeIf { it.enabled && it.username == login }
            ?: throw UsernameNotFoundException("No active membership")
        return MemberPrincipal(member.username, member.passwordHash, member.team.role.name, project.binding,
            member.id!!, member.version, member.team.version)
    }

    fun current(principal: Any?): Boolean = principal !is MemberPrincipal ||
        (principal.binding == project.binding && members.validSession(principal.id, principal.memberVersion, principal.teamVersion))
}

/** Check the persisted versions on every protected request, including on other Admin replicas. */
class MembershipFilter(private val directory: ProjectDirectory) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val authentication = SecurityContextHolder.getContext().authentication
        if (authentication != null && !directory.current(authentication.principal)) {
            SecurityContextHolder.clearContext()
            request.getSession(false)?.invalidate()
            response.sendError(403)
            return
        }
        chain.doFilter(request, response)
    }
}
