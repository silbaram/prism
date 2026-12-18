package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table

@Entity
@Table(name = "experiment_identities")
class ExperimentIdentityEntity(
    @Id @Column(name = "account_hash", length = 64) val accountHash: String,
    @Column(name = "user_id", length = 43, nullable = false, unique = true) val userId: String
)
