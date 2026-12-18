package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*

@Entity
@Table(name = "prism_installation")
class InstallationIdentity(
    @Id val id: Int,
    @Column(nullable = false, length = 16) val stage: String,
    @Column(nullable = false, length = 64) val installationId: String,
    @Column(nullable = false, length = 32) val projectKey: String
)
