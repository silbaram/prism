package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import java.time.Instant

enum class TeamRole(val label: String) {
    VIEWER("조회자"), ADMIN("실험 관리자"), APPROVER("운영 승인자")
}

@Entity @Table(name = "project_teams")
class ProjectTeam(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @Column(length = 80, nullable = false, unique = true) val name: String,
    @Column(name = "team_role", length = 16, nullable = false) @Enumerated(EnumType.STRING) var role: TeamRole,
    @Version var version: Long = 0
)

@Entity @Table(name = "project_members")
class ProjectMember(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @Column(length = 100, nullable = false, unique = true) val username: String,
    @Column(length = 60, nullable = false) var passwordHash: String,
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "team_id") var team: ProjectTeam,
    @Column(nullable = false) var enabled: Boolean = true,
    @Version var version: Long = 0
)

@Entity @Table(name = "project_access_log")
class ProjectAccessLog(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
    @Column(length = 100, nullable = false) val actor: String,
    @Column(length = 512, nullable = false) val description: String,
    @Column(nullable = false) val changedAt: Instant = Instant.now()
)
