package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import org.springframework.data.jpa.repository.*

interface ProjectTeamRepository : JpaRepository<ProjectTeam, Long> {
    fun findAllByOrderByName(): List<ProjectTeam>
    fun existsByName(name: String): Boolean
}

interface ProjectMemberRepository : JpaRepository<ProjectMember, Long> {
    @EntityGraph(attributePaths = ["team"])
    fun findByUsername(username: String): ProjectMember?
    @EntityGraph(attributePaths = ["team"])
    fun findAllByOrderByUsername(): List<ProjectMember>
    fun findByTeamId(teamId: Long): List<ProjectMember>

    @Query("""select count(m) > 0 from ProjectMember m where m.id = :id and m.enabled = true
        and m.version = :memberVersion and m.team.version = :teamVersion""")
    fun validSession(id: Long, memberVersion: Long, teamVersion: Long): Boolean
}

interface ProjectAccessLogRepository : JpaRepository<ProjectAccessLog, Long> {
    fun findTop30ByOrderByIdDesc(): List<ProjectAccessLog>
}
