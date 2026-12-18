package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.admin.security.BootstrapAccounts
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.ZoneOffset

data class MemberView(val id: Long, val username: String, val teamId: Long, val enabled: Boolean, val version: Long)
data class TeamOverview(val roles: List<TeamRole>, val teams: List<ProjectTeam>, val members: List<MemberView>,
                        val history: List<ProjectAccessLog>)

@Service
@Transactional
class ProjectTeamService(private val teams: ProjectTeamRepository, private val members: ProjectMemberRepository,
                         private val history: ProjectAccessLogRepository, private val accounts: BootstrapAccounts,
                         private val population: PopulationService, private val approvals: ExperimentApprovalRepository,
                         private val encoder: PasswordEncoder) {
    private val actor get() = SecurityContextHolder.getContext().authentication ?: denied()
    private fun denied(): Nothing = throw AccessDeniedException("Project team access denied")

    // An experiment author cannot issue, reset, or repurpose an approval account.
    private fun roles(): List<TeamRole> = when {
        actor.authorities.any { it.authority == "MANAGE_TEAM" } -> listOf(TeamRole.VIEWER, TeamRole.ADMIN)
        actor.authorities.any { it.authority == "MANAGE_REVIEWERS" } -> listOf(TeamRole.APPROVER)
        else -> denied()
    }

    private fun checkRole(role: TeamRole) {
        if (role !in roles()) denied()
    }

    private fun team(id: Long) = teams.findById(id).orElseThrow { IllegalArgumentException() }.also { checkRole(it.role) }
    private fun audit(message: String) {
        history.save(ProjectAccessLog(actor = actor.name, description = message))
    }

    // Called while holding the same lock as approval requests and decisions.
    private fun cancelPending(authors: Set<String>) {
        if (authors.isEmpty()) return
        val now = LocalDateTime.now(ZoneOffset.UTC)
        for (request in approvals.findByStateOrderByIdAsc(ApprovalState.PENDING)) {
            if (request.requestedBy !in authors) continue
            request.state = ApprovalState.CANCELLED
            request.decidedBy = actor.name
            request.decidedAt = now
            request.comment = "요청자 권한 회수로 자동 취소"
        }
    }

    private fun checkVersion(expected: Long, actual: Long) {
        if (expected != actual) throw OptimisticLockingFailureException("Membership changed")
    }

    @Transactional(readOnly = true)
    fun overview(): TeamOverview {
        val roles = roles()
        val visible = teams.findAllByOrderByName().filter { it.role in roles }
        val users = members.findAllByOrderByUsername().filter { it.team.role in roles }.map {
            MemberView(it.id!!, it.username, it.team.id!!, it.enabled, it.version)
        }
        return TeamOverview(roles, visible, users, history.findTop30ByOrderByIdDesc())
    }

    fun create(name: String, role: TeamRole) {
        checkRole(role)
        val label = name.trim()
        requireValidInput(label.length in 1..80 && label.none { it.isISOControl() }) { "팀 이름은 1~80자로 입력하세요." }
        requireValidInput(!teams.existsByName(label)) { "이미 등록한 팀 이름입니다." }
        teams.save(ProjectTeam(name = label, role = role))
        audit("$label 팀 생성 · ${role.label}")
    }

    fun changeRole(id: Long, version: Long, role: TeamRole) {
        checkRole(role)
        population.lock()
        val team = team(id)
        checkVersion(version, team.version)
        if (role == team.role) return
        if (team.role == TeamRole.ADMIN) cancelPending(members.findByTeamId(id).map { it.username }.toSet())
        audit("${team.name} 팀 권한 변경 · ${team.role.label} → ${role.label}")
        team.role = role
    }

    private fun hash(password: String): String {
        requireValidInput(password.isNotBlank() && password.length >= 12 && password.toByteArray().size <= 72 &&
            password.none { it.isISOControl() }) { "비밀번호를 12자 이상, UTF-8 기준 72바이트 이하로 입력하세요." }
        return requireNotNull(encoder.encode(password))
    }

    fun add(username: String, password: String, teamId: Long) {
        val team = team(teamId)
        val login = username.trim().lowercase()
        requireValidInput(login.matches(Regex("[a-z0-9][a-z0-9_.@-]{0,99}"))) { "계정 이름 형식을 확인하세요." }
        requireValidInput(!accounts.users.userExists(login) && members.findByUsername(login) == null) {
            "이미 등록한 계정입니다. 중지한 계정도 재사용할 수 없습니다."
        }
        members.save(ProjectMember(username = login, passwordHash = hash(password), team = team))
        audit("$login 계정 추가 · ${team.name} 팀")
    }

    fun update(id: Long, version: Long, teamId: Long, enabled: Boolean, newPassword: String) {
        val replacement = newPassword.takeIf { it.isNotEmpty() }?.let(::hash)
        population.lock()
        val member = members.findById(id).orElseThrow { IllegalArgumentException() }
        checkRole(member.team.role)
        checkVersion(version, member.version)
        val target = team(teamId)
        val changes = buildList {
            if (member.team.id != target.id) add("${member.team.name} → ${target.name}")
            if (member.enabled != enabled) add(if (enabled) "접근 복구" else "접근 중지")
            if (replacement != null) {
                member.passwordHash = replacement
                add("비밀번호 재설정")
            }
        }
        if (changes.isEmpty()) return
        if (member.team.role == TeamRole.ADMIN && (!enabled || target.role != TeamRole.ADMIN))
            cancelPending(setOf(member.username))
        member.team = target
        member.enabled = enabled
        audit("${member.username} · ${changes.joinToString()}")
    }
}
