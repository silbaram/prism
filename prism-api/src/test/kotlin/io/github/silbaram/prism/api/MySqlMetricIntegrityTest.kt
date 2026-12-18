package io.github.silbaram.prism.api

import io.github.silbaram.prism.infrastructure.analysis.FinalizedOutcome
import io.github.silbaram.prism.infrastructure.analysis.ObservationFinalizationStore
import io.github.silbaram.prism.api.conversion.application.port.`in`.ExposureReference
import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionCommand
import io.github.silbaram.prism.api.conversion.application.port.`in`.TrackConversionResult
import io.github.silbaram.prism.api.conversion.application.service.TrackConversionService
import io.github.silbaram.prism.api.conversion.application.port.out.LoadImpressionPort
import io.github.silbaram.prism.api.event.DirectConversionWriter
import io.github.silbaram.prism.api.event.DirectExposureWriter
import io.github.silbaram.prism.api.event.EventIngestionService
import io.github.silbaram.prism.api.persistence.RemoteExposure
import io.github.silbaram.prism.api.persistence.RemoteExposureStore
import io.github.silbaram.prism.api.qa.QaPreviewService
import io.github.silbaram.prism.api.identity.IdentityService
import io.github.silbaram.prism.common.rest.dto.identity.ExperimentIdentity
import io.github.silbaram.prism.api.traffic.AssignmentBusy
import io.github.silbaram.prism.api.traffic.Rejection
import io.github.silbaram.prism.api.traffic.application.port.out.LoadExperimentPort
import io.github.silbaram.prism.api.traffic.application.port.out.RecordImpressionPort
import io.github.silbaram.prism.common.rest.dto.event.*
import io.github.silbaram.prism.common.rest.dto.qa.QaConversionRequest
import io.github.silbaram.prism.common.rest.dto.qa.QaPreviewRequest
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.*
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.Instant
import java.util.UUID
import java.util.TimeZone
import java.util.concurrent.*

/** Run with :prism-api:mysqlTest. Creates and drops only its own uniquely named databases. */
@Tag("mysql")
class MySqlMetricIntegrityTest {
    @ParameterizedTest(name = "JVM zone = {0}")
    @ValueSource(strings = ["UTC", "Asia/Seoul"])
    fun `MySQL schema preserves exact identities and exposure attribution`(zone: String) {
        val originalZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        try { verifySchema() } finally { TimeZone.setDefault(originalZone) }
    }

    private fun verifySchema() {
        val baseUrl = requireNotNull(System.getenv("PRISM_TEST_MYSQL_URL"))
        val username = System.getenv("PRISM_TEST_MYSQL_USERNAME") ?: "root"
        val password = System.getenv("PRISM_TEST_MYSQL_PASSWORD") ?: ""
        val database = "prism_test_${UUID.randomUUID().toString().replace("-", "")}"
        val url = baseUrl.substringBefore('?').trimEnd('/') + "/$database" +
            "?" + baseUrl.substringAfter('?', "").let { if (it.isEmpty()) "" else "$it&" } +
            "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&preserveInstants=true"
        DriverManager.getConnection(baseUrl, username, password).use { admin ->
            // Deliberately retain the problematic old default: columns must override it.
            admin.createStatement().use {
                it.execute("CREATE DATABASE $database CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
            }
            try {
                DriverManager.getConnection(url, username, password).use { connection ->
                    ScriptUtils.executeSqlScript(connection, ClassPathResource("schema.sql"))
                    connection.createStatement().use { statement ->
                        assertThrows(SQLException::class.java) {
                            statement.executeUpdate("INSERT INTO experiments (experiment_key, description, status) VALUES ('missing-goal', '', 'DRAFT')")
                        }
                        assertThrows(SQLException::class.java) {
                            statement.executeUpdate("INSERT INTO experiments (experiment_key, description, status, goal_event_name) VALUES ('blank-goal', '', 'DRAFT', '  ')")
                        }
                        assertThrows(SQLException::class.java) {
                            statement.executeUpdate("INSERT INTO experiment_changes (experiment_id, experiment_key, action) VALUES (1, 'audit', 'CREATE')")
                        }
                        assertThrows(SQLException::class.java) {
                            statement.executeUpdate("INSERT INTO experiment_changes (experiment_id, experiment_key, action, actor) VALUES (1, 'audit', 'CREATE', ' ')")
                        }
                        statement.executeUpdate("INSERT INTO feature_definitions (feature_key, description, parameters_json) VALUES ('checkout.summary', 'Summary', '{}')")
                        statement.executeUpdate("INSERT INTO experiments (experiment_key, description, goal_event_name, status, feature_key) VALUES " +
                            "('first-settings', '', 'purchase', 'ACTIVE', 'checkout.summary'), ('second-settings', '', 'purchase', 'DRAFT', 'checkout.summary')")
                        assertThrows(SQLException::class.java) {
                            statement.executeUpdate("UPDATE experiments SET status = 'SCHEDULED' WHERE experiment_key = 'second-settings'")
                        }
                        statement.executeUpdate("UPDATE experiments SET status = 'PAUSED' WHERE experiment_key = 'first-settings'")
                        assertEquals(1, statement.executeUpdate("UPDATE experiments SET status = 'ACTIVE' WHERE experiment_key = 'second-settings'"))
                        statement.executeUpdate("DELETE FROM experiments WHERE experiment_key IN ('first-settings', 'second-settings')")
                        statement.executeUpdate("DELETE FROM feature_definitions WHERE feature_key = 'checkout.summary'")
                    }
                    assertExactCollations(connection)
                    assertEquals(3L, scalar(connection, """SELECT COUNT(*) FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA = DATABASE() AND IS_NULLABLE = 'NO' AND
                        ((TABLE_NAME = 'log_conversion' AND COLUMN_NAME = 'impression_id') OR
                         (TABLE_NAME = 'experiment_qa_exposures' AND COLUMN_NAME = 'goal_event_name') OR
                         (TABLE_NAME = 'pipeline_outbox' AND COLUMN_NAME = 'created_at'))"""))
                    assertEquals(1L, scalar(connection, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'analysis_plans' AND COLUMN_NAME = 'sample_design_json' AND IS_NULLABLE = 'YES'"))
                    assertEquals(1L, scalar(connection, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pipeline_outbox' AND COLUMN_NAME = 'created_at' AND DATETIME_PRECISION = 6"))
                    assertEquals(1L, scalar(connection, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'targeting_attributes' AND COLUMN_NAME = 'attribute_name' AND COLLATION_NAME = 'utf8mb4_0900_bin'"))
                    assertEquals(2L, scalar(connection, "SELECT COUNT(*) FROM information_schema.STATISTICS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND INDEX_NAME IN ('idx_impression_journey', 'idx_conversion_journey') " +
                        "AND COLUMN_NAME = 'variant' AND SUB_PART = 191"))
                    assertEquals(2L, scalar(connection, "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('log_impression', 'log_conversion') " +
                        "AND COLUMN_NAME = 'timestamp' AND DATETIME_PRECISION = 6"))
                    assertEquals(4L, scalar(connection, "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'saved_funnels' " +
                        "AND COLUMN_NAME IN ('from_at', 'until_at', 'created_at', 'updated_at') AND DATETIME_PRECISION = 6"))
                    assertEquals(2L, scalar(connection, "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'saved_funnels' " +
                        "AND COLUMN_NAME IN ('from_at', 'until_at') AND DATA_TYPE = 'datetime'"))
                    assertEquals(2L, scalar(connection, "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'saved_funnels' " +
                        "AND COLUMN_NAME IN ('created_at', 'updated_at') AND DATA_TYPE = 'timestamp'"))
                }

                SpringApplicationBuilder(PrismApiApplication::class.java).web(WebApplicationType.NONE).run(
                    "--spring.datasource.url=$url", "--spring.datasource.username=$username",
                    "--spring.datasource.password=$password", "--spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                    "--prism.assignment.writers=1", "--prism.assignment.queue-capacity=1",
                    "--spring.datasource.hikari.maximum-pool-size=1", "--spring.datasource.hikari.connection-timeout=2000",
                    "--spring.jpa.hibernate.ddl-auto=validate", "--spring.sql.init.mode=never",
                    "--spring.jpa.properties.hibernate.show_sql=false", "--spring.main.banner-mode=off"
                ).use { context ->
                    val identities = context.getBean(IdentityService::class.java)
                    val guest = ExperimentIdentity.newAnonymousId()
                    assertEquals(guest, identities.resolve("account", guest))
                    assertNull(identities.resolve("Account", guest))
                    assertEquals(guest, identities.resolve("account", null))
                    val member = requireNotNull(identities.resolve("Account", null))
                    assertNotEquals(guest, member)
                    assertNull(identities.resolve("Account", ExperimentIdentity.newAnonymousId()))
                    assertEquals(member, identities.resolve("Account", null))
                    val experiments = context.getBean(ExperimentRepository::class.java)
                    val impressions = context.getBean(ImpressionLogRepository::class.java)
                    val conversions = context.getBean(ConversionLogRepository::class.java)
                    val changes = context.getBean(ExperimentChangeRepository::class.java)
                    val definitions = context.getBean(EventDefinitionRepository::class.java)
                    val qaAssignments = context.getBean(QaAssignmentRepository::class.java)
                    val qaPreview = context.getBean(QaPreviewService::class.java)
                    val qaExposures = context.getBean(QaExposureRepository::class.java)
                    val qaExperiment = experiments.save(ExperimentEntity(key = "native-qa", description = "", goalEventName = "purchase").apply {
                        addVariant(VariantEntity(name = "B", weight = 100))
                    })
                    val qaExpiry = LocalDateTime.parse("2040-01-02T03:04:05.123456")
                    val qaUsers = listOf("Qa", "qa", "qa ", "qá", "테스트")
                    qaAssignments.saveAllAndFlush(qaUsers.map { user ->
                        QaAssignmentEntity(experiment = qaExperiment, userId = user, variant = "B", expiresAt = qaExpiry)
                    })
                    qaUsers.forEach { user ->
                        val stored = qaAssignments.findByExperimentIdAndUserId(qaExperiment.id!!, user)!!
                        assertEquals(user, stored.userId)
                        assertEquals(qaExpiry, stored.expiresAt)
                    }
                    val preview = qaPreview.preview(QaPreviewRequest("Qa", qaExperiment.key))
                    qaPreview.recordExposure(preview.exposure)
                    qaPreview.recordConversion(QaConversionRequest(qaExperiment.key, preview.exposure.id, "purchase"))
                    val latest = qaPreview.preview(QaPreviewRequest("qa ", qaExperiment.key))
                    qaPreview.recordExposure(latest.exposure)
                    val qaNow = LocalDateTime.now(ZoneOffset.UTC)
                    val qaId = requireNotNull(qaExperiment.id)
                    val exposedAt = qaExposures.findById(latest.exposure.id).orElseThrow().exposedAt
                    val convertedAt = qaExposures.findById(preview.exposure.id).orElseThrow().convertedAt
                    assertNotNull(convertedAt)
                    assertEquals(listOf(QaVariantAssignmentCount("B", 5)), qaAssignments.countActiveByVariant(qaId, qaNow, listOf("A", "B")))
                    assertTrue(qaAssignments.countActiveByVariant(qaId, qaExpiry, listOf("B")).isEmpty())
                    assertEquals(listOf(QaVariantEvidence("B", exposedAt, convertedAt, convertedAt)),
                        qaExposures.findCurrentEvidence(qaId, "purchase", qaNow.minusDays(1), qaNow))
                    assertEquals(listOf(QaVariantEvidence("B", exposedAt, null, null)),
                        qaExposures.findCurrentEvidence(qaId, "Purchase", qaNow.minusDays(1), qaNow))
                    assertTrue(qaExposures.findCurrentEvidence(qaId, "purchase", qaNow.plusDays(1), qaNow.plusDays(2)).isEmpty())
                    val delayedAt = qaNow.withNano(0).plusMinutes(1)
                    val oldAssignment = qaAssignments.findById(preview.exposure.assignmentId).orElseThrow()
                    qaExposures.save(QaExposureEntity(UUID.randomUUID().toString(), oldAssignment, preview.exposure.assignmentVersion,
                        qaExperiment.variants.single(), "purchase", delayedAt.minusDays(31), delayedAt))
                    assertEquals(listOf(QaVariantEvidence("B", exposedAt, delayedAt, convertedAt)),
                        qaExposures.findCurrentEvidence(qaId, "purchase", delayedAt.minusDays(30), delayedAt))
                    assertEquals(listOf(QaVariantEvidence("B", null, delayedAt, null)),
                        qaExposures.findCurrentEvidence(qaId, "purchase", delayedAt, delayedAt))
                    experiments.delete(qaExperiment)
                    assertEquals(0L, qaAssignments.count())
                    assertEquals(0L, qaExposures.count())
                    val pages = context.getBean(PageViewRepository::class.java)
                    val pageExposure = impressions.save(ImpressionLogEntity(experimentKey = "native-pages", variant = "A", userId = "Visitor"))
                    val pageTime = LocalDateTime.parse("2026-10-02T03:04:05.123456")
                    pages.saveAndFlush(PageViewEntity(impressionId = requireNotNull(pageExposure.id), experimentKey = "native-pages",
                        variant = "A", userId = "Visitor", sessionId = UUID.randomUUID().toString(), occurredAt = pageTime, path = "/cart"))
                    val limit = org.springframework.data.domain.PageRequest.ofSize(10)
                    assertEquals(pageTime, pages.readWindow("native-pages", pageTime, pageTime.plusSeconds(1), "A", "Visitor", limit)
                        .single().occurredAt)
                    assertTrue(pages.readWindow("native-pages", pageTime, pageTime.plusSeconds(1), "A", "visitor", limit).isEmpty())
                    assertTrue(pages.readWindow("native-pages", pageTime.minusSeconds(1), pageTime, null, null, limit).isEmpty())
                    impressions.delete(pageExposure)
                    assertEquals(0L, pages.count())
                    val exactEvents = listOf("catalog-event", "Catalog-event", "catalog-event ", "catalog_%!")
                    definitions.saveAllAndFlush(exactEvents.map { EventDefinitionEntity(name = it, description = "catalog") })
                    assertEquals(exactEvents.toSet(), definitions.findAll().map { it.name }.toSet())
                    assertEquals(listOf("catalog-event "), definitions.findByNameIn(listOf("catalog-event ")).map { it.name })
                    assertEquals(listOf("catalog_%!"), definitions.findNames("%catalog!_!%!!%", org.springframework.data.domain.PageRequest.of(0, 100)))
                    val auditTime = Instant.parse("2026-09-13T02:03:04.123456Z")
                    val scheduleStart = LocalDateTime.ofInstant(auditTime, java.time.ZoneOffset.UTC)
                    val scheduled = experiments.save(ExperimentEntity(key = "native-schedule", description = "", goalEventName = "purchase",
                        status = ExperimentStatus.SCHEDULED, configurationLocked = true, trafficAllocation = 5,
                        startsAt = scheduleStart, endsAt = scheduleStart.plusHours(1),
                        guardrailEventNames = linkedSetOf("error", "Error")))
                    assertFalse(experiments.findScheduleCandidates(scheduleStart.minusSeconds(1)).contains(scheduled.id))
                    assertTrue(experiments.findScheduleCandidates(scheduleStart).contains(scheduled.id))
                    val tx = org.springframework.transaction.support.TransactionTemplate(context.getBean(org.springframework.transaction.PlatformTransactionManager::class.java))
                    tx.executeWithoutResult { transaction ->
                        val loader = context.getBean(LoadExperimentPort::class.java)
                        val design = ExperimentEntity(key = "native-definition", description = "", goalEventName = "purchase",
                            status = ExperimentStatus.ACTIVE, startsAt = scheduleStart, endsAt = scheduleStart.plusHours(1),
                            stickyBucketing = true, trafficAllocation = 35).apply {
                            addVariant(VariantEntity(name = "B", weight = 30))
                            addVariant(VariantEntity(name = "A", weight = 70))
                            addTargetingRule(TargetingRuleEntity(expression = "first"))
                            addTargetingRule(TargetingRuleEntity(expression = "second"))
                        }
                        experiments.saveAndFlush(design)
                        val loaded = requireNotNull(loader.loadExperiment(design.key))
                        assertNull(loaded.window)
                        assertNull(loader.loadExperiment(design.key.uppercase()))
                        assertEquals(auditTime, loaded.experiment.startsAt)
                        assertEquals(auditTime.plusSeconds(3600), loaded.experiment.endsAt)
                        assertEquals(35, loaded.experiment.trafficAllocation)
                        assertTrue(loaded.experiment.stickyBucketing)
                        assertEquals(listOf("B" to 30, "A" to 70), loaded.experiment.variants.map { it.name to it.weight })
                        assertEquals(listOf("first", "second"), loaded.experiment.targetingRules.map { it.condition })
                        transaction.setRollbackOnly()
                    }
                    val rules = context.getBean(GuardrailRuleRepository::class.java)
                    val alerts = context.getBean(GuardrailAlertRepository::class.java)
                    val monitored = rules.save(GuardrailRuleEntity(experiment = scheduled, eventName = "error", controlVariant = "A",
                        minimumUsers = 100, thresholdPoints = java.math.BigDecimal.ONE, recipient = "oncall", enabled = true))
                    fun incident() = GuardrailAlertEntity(rule = monitored, variant = "B", controlVariant = "A",
                        controlUsers = 0, controlExposed = 100, variantUsers = 1, variantExposed = 100, minimumUsers = 100,
                        thresholdPoints = java.math.BigDecimal.ONE, recipient = "oncall", openedAt = scheduleStart)
                    val previous = alerts.save(incident())
                    tx.executeWithoutResult {
                        assertEquals(0, alerts.closeOpen(-1L, scheduleStart, "감시 종료"))
                        assertEquals(1, alerts.closeOpen(scheduled.id!!, scheduleStart, "운영자 일시중지"))
                    }
                    assertEquals(scheduleStart, alerts.findById(previous.id!!).orElseThrow().closedAt)
                    val next = alerts.save(incident()) // Closing releases MySQL's unique slot for the next episode.
                    assertEquals(next.id, alerts.findByRuleExperimentIdAndClosedAtIsNullOrderByIdDesc(scheduled.id!!).single().id)
                    tx.executeWithoutResult {
                        val stored = experiments.findById(scheduled.id!!).orElseThrow()
                        assertEquals(5, stored.trafficAllocation)
                        assertEquals(scheduleStart, stored.startsAt)
                        assertEquals(setOf("error", "Error"), stored.guardrailEventNames)
                    }
                    val change = changes.save(ExperimentChangeEntity(experimentId = 987654321L,
                        experimentKey = "audit-exact ", action = "UPDATE", beforeSnapshot = "{\"status\":\"DRAFT\"}",
                        afterSnapshot = "{\"status\":\"ACTIVE\"}",
                        changedAt = LocalDateTime.ofInstant(auditTime, java.time.ZoneOffset.UTC), actor = "operator"))
                    assertEquals(change.beforeSnapshot, changes.findById(change.id!!).orElseThrow().beforeSnapshot)
                    assertEquals("operator", changes.findById(change.id!!).orElseThrow().actor)
                    // A snapshot contains all targeting rules; multiple valid TEXT rows can exceed one TEXT column.
                    val largeSnapshot = "{\"targetingRules\":[\"${"x".repeat(40_000)}\",\"${"y".repeat(40_000)}\"]}"
                    val largeChange = changes.save(ExperimentChangeEntity(experimentId = 987654321L,
                        experimentKey = "audit-large", action = "UPDATE", beforeSnapshot = largeSnapshot,
                        afterSnapshot = largeSnapshot, actor = "test"))
                    assertEquals(largeSnapshot, changes.findById(largeChange.id!!).orElseThrow().afterSnapshot)
                    DriverManager.getConnection(url, username, password).use { connection ->
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT UNIX_TIMESTAMP(starts_at) FROM experiments WHERE id = ${scheduled.id}").use {
                                assertTrue(it.next())
                                assertEquals(java.math.BigDecimal("1789264984.123456"), it.getBigDecimal(1))
                            }
                            statement.executeQuery("SELECT UNIX_TIMESTAMP(changed_at) FROM experiment_changes WHERE id = ${change.id}").use {
                                assertTrue(it.next())
                                assertEquals(java.math.BigDecimal("1789264984.123456"), it.getBigDecimal(1))
                            }
                        }
                    }
                    val lookup = context.getBean(LoadImpressionPort::class.java)
                    val tracker = context.getBean(TrackConversionService::class.java)
                    fun track(user: String, key: String = "checkout", event: String = "purchase") =
                        tracker.trackConversion(TrackConversionCommand(userId = user, experimentKey = key, eventName = event))

                    val keys = listOf("checkout", "Checkout", "chéckout", "checkout ")
                    keys.forEach { key ->
                        experiments.save(ExperimentEntity(key = key, description = "exact identity", goalEventName = "purchase").apply {
                            addVariant(VariantEntity(name = "A", weight = 100))
                        })
                    }
                    assertEquals(keys.size, keys.map { experiments.findByKey(it)!!.id }.toSet().size)
                    val ahead = LocalDateTime.now().plusHours(1)
                    impressions.save(ImpressionLogEntity(experimentKey = "checkout", variant = "A", userId = "User-1", timestamp = ahead))
                    val otherUsers = listOf("user-1", "User-1 ", "Usér-1")
                    otherUsers.forEach { user ->
                        assertNull(lookup.loadLatestImpression(user, "checkout"))
                        assertInstanceOf(TrackConversionResult.Rejected::class.java, track(user))
                    }
                    keys.drop(1).forEach { key ->
                        assertNull(lookup.loadLatestImpression("User-1", key))
                        assertInstanceOf(TrackConversionResult.Rejected::class.java, track("User-1", key))
                    }
                    assertEquals(0L, conversions.count())
                    impressions.save(ImpressionLogEntity(experimentKey = "checkout", variant = "A", userId = "user-1", timestamp = ahead))
                    assertInstanceOf(TrackConversionResult.Recorded::class.java, track("User-1"))
                    assertEquals(2L, impressions.countImpressionsByVariant("checkout").single()[1])
                    assertEquals(1L, conversions.countConversionsByVariant("checkout", "purchase").single()[1])
                    otherUsers.drop(1).forEach { user ->
                        impressions.save(ImpressionLogEntity(experimentKey = "checkout", variant = "A", userId = user, timestamp = ahead))
                        assertInstanceOf(TrackConversionResult.Recorded::class.java, track(user))
                    }
                    assertEquals(4L, impressions.countImpressionsByVariant("checkout").single()[1])
                    assertEquals(3L, conversions.countConversionsByVariant("checkout", "purchase").single()[1])
                    listOf("Purchase", "púrchase", "purchase ").forEach { event ->
                        assertInstanceOf(TrackConversionResult.Recorded::class.java, track("user-1", event = event))
                    }
                    assertEquals(3L, conversions.countConversionsByVariant("checkout", "purchase").single()[1])
                    assertEquals(4, conversions.countEventsByVariant("checkout").size)
                    val guardrailCounts = conversions.guardrailUsers("checkout", listOf("purchase", "purchase "), ahead.plusDays(1))
                        .associate { (it.eventName to it.variant) to it.users }
                    assertEquals(mapOf((null to "A") to 4L, ("purchase" to "A") to 3L, ("purchase " to "A") to 1L), guardrailCounts)


                    listOf("a", "A ").forEach { variant ->
                        val latest = impressions.save(ImpressionLogEntity(experimentKey = "checkout", variant = variant,
                            userId = "User-1", timestamp = ahead.minusMinutes(1)))
                        assertEquals(latest.id, lookup.loadLatestImpression("User-1", "checkout")!!.id)
                        assertInstanceOf(TrackConversionResult.Recorded::class.java, track("User-1"))
                        val stored = conversions.findAll().filter { it.impressionId == latest.id }.single()
                        assertEquals(variant, stored.variant)
                        assertTrue(stored.timestamp < latest.timestamp)
                    }
                    assertEquals(setOf("A", "a", "A "), impressions.countImpressionsByVariant("checkout").map { it[0] }.toSet())
                    val goals = conversions.countConversionsByVariant("checkout", "purchase").associate { it[0] to it[1] }
                    assertEquals(mapOf("A" to 3L, "a" to 1L, "A " to 1L), goals)
                    verifyAdvancedAnalysis(context)
                    verifyConcurrentEnrollment(context)
                    verifyScale(context)
                    verifyEventIngestion(context.getBean(EventIngestionService::class.java), impressions, conversions)
                    verifyOccurrenceOrder(context.getBean(EventIngestionService::class.java), lookup, impressions,
                        context.getBean(javax.sql.DataSource::class.java))
                    verifyJourneys(context)
                    verifySavedFunnels(context)
                    val ingestion = context.getBean(EventIngestionService::class.java)
                    val events = listOf("Batch", "batch ", "batch").map { user ->
                        ClientEvent(UUID.randomUUID().toString(), "exposure", user, "checkout", "A",
                            auditTime.toString(), "b".repeat(64))
                    }
                    val writer = context.getBean(DirectExposureWriter::class.java)
                    assertEquals(List(3) { EventStatus.ACCEPTED }, writer.write(events)?.map { it.status })
                    val contexts = listOf(
                        ExposureAnalysisContext(mapOf("device" to "Mobile", "ignored" to "x"), 12.5, "2026-09-12T00:00:00Z"),
                        ExposureAnalysisContext(mapOf("device" to "MOBILE"), 42.0, "2026-09-12T00:00:00.000001Z"),
                        null
                    )
                    val planned = events.mapIndexed { i, event ->
                        event.copy(eventId = UUID.randomUUID().toString(), experimentKey = "native-analysis", analysis = contexts[i])
                    }
                    assertEquals(List(3) { EventStatus.ACCEPTED }, writer.write(planned)?.map { it.status })
                    val batchRows = context.getBean(AnalysisObservationRepository::class.java).findAll()
                        .filter { row -> planned.any { it.userId == row.userId } }
                    assertEquals(3, batchRows.size)
                    assertEquals(List(3) { EventStatus.DUPLICATE }, writer.write(planned)?.map { it.status })
                    for (row in batchRows) {
                        assertEquals(if (row.userId == "Batch") """{"device":"Mobile"}""" else "{}", row.segmentsJson)
                        assertEquals(if (row.userId == "Batch") 12.5 else null, row.baselineValue)
                        assertEquals(scheduleStart, row.exposedAt)
                        assertEquals(scheduleStart.plusHours(1), row.outcomeEndsAt)
                        assertEquals(scheduleStart.plusHours(2), row.maturesAt)
                        assertNull(row.invalidReason)
                    }
                    val purchases = planned.map { exposure ->
                        exposure.copy(eventId = UUID.randomUUID().toString(), type = "conversion", analysis = null,
                            eventName = "purchase", exposureEventId = exposure.eventId)
                    }
                    val buyer = context.getBean(DirectConversionWriter::class.java)
                    assertEquals(List(3) { EventStatus.ACCEPTED }, buyer.write(purchases)?.map { it.status })
                    assertEquals(List(3) { EventStatus.DUPLICATE }, buyer.write(purchases)?.map { it.status })
                    for (purchase in purchases) {
                        val sale = conversions.findAll().single { it.eventId == purchase.eventId }
                        assertEquals(scheduleStart, sale.timestamp)
                        assertEquals(impressions.findByEventId(purchase.exposureEventId!!)!!.id, sale.impressionId)
                    }
                    val frozen = batchRows.first()
                    frozen.finalizedAt = frozen.maturesAt
                    frozen.outcomeValue = 0
                    val observations = context.getBean(AnalysisObservationRepository::class.java)
                    observations.saveAndFlush(frozen)
                    val late = purchases.map { it.copy(eventId = UUID.randomUUID().toString()) }
                    assertNull(buyer.write(late))
                    assertTrue(ingestion.ingest(late).results.all { it.status == EventStatus.ACCEPTED })
                    assertEquals("LATE_CONVERSION_AFTER_FINALIZATION", observations.findById(frozen.id).orElseThrow().invalidReason)
                    val earlier = planned.first { it.userId != frozen.userId }.copy(
                        eventId = UUID.randomUUID().toString(), timestamp = auditTime.minusSeconds(5).toString(),
                        analysis = ExposureAnalysisContext(mapOf("device" to "mobile"), 8.5, "2026-09-11T00:00:00Z"))
                    assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(earlier)).results.single().status)
                    val shifted = observations.findById(batchRows.single { it.userId == earlier.userId }.id).orElseThrow()
                    assertEquals(impressions.findByEventId(earlier.eventId)!!.id, shifted.exposureId)
                    assertEquals(scheduleStart.minusSeconds(5), shifted.exposedAt)
                    assertEquals(shifted.exposedAt.plusHours(1), shifted.outcomeEndsAt)
                    assertEquals(shifted.exposedAt.plusHours(2), shifted.maturesAt)
                    assertEquals("""{"device":"mobile"}""", shifted.segmentsJson)
                    assertEquals(8.5, shifted.baselineValue)
                    assertTrue(ingestion.ingest(events).results.all { it.status == EventStatus.DUPLICATE })
                    for (event in events) {
                        val stored = requireNotNull(impressions.findByEventId(event.eventId))
                        assertEquals(scheduleStart, stored.timestamp)
                        assertEquals(event.userId, stored.userId)
                    }
                }
            } finally {
                admin.createStatement().use { it.execute("DROP DATABASE $database") }
            }
        }
    }

    private fun verifySavedFunnels(context: org.springframework.context.ConfigurableApplicationContext) {
        val experiments = context.getBean(ExperimentRepository::class.java)
        val funnels = context.getBean(SavedFunnelRepository::class.java)
        val experiment = experiments.saveAndFlush(ExperimentEntity(key = "native-funnels", description = "", goalEventName = "purchase"))
        val other = experiments.saveAndFlush(ExperimentEntity(key = "native-funnels-other", description = "", goalEventName = "purchase"))
        val experimentId = experiment.id!!
        val otherId = other.id!!
        val at = LocalDateTime.of(2026, 9, 13, 2, 3, 4, 123456000)
        val steps = listOf("장바구니", "quote\"\\\n", "purchase ")
        val stepsJson = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().writeValueAsString(steps)
        val names = listOf("Checkout", "checkout", "Checkout ", "체크아웃")
        val saved = names.map { name ->
            funnels.saveAndFlush(SavedFunnelEntity(experiment = experiment, name = name,
                description = "설명".repeat(500), stepsJson = stepsJson, windowHours = 24, periodMode = "FIXED",
                fromAt = at, untilAt = at.plusDays(1), createdAt = at, updatedAt = at.plusHours(1)))
        }
        val page = org.springframework.data.domain.PageRequest.of(0, 1)
        val all = org.springframework.data.domain.PageRequest.of(0, 100)
        assertEquals(names, funnels.findByExperimentIdOrderByIdAsc(experimentId, all).map { it.name })
        val paged = mutableListOf<Long>()
        var afterId = 0L
        while (true) {
            val row = funnels.findByExperimentIdAndIdGreaterThanOrderByIdAsc(experimentId, afterId, page).singleOrNull() ?: break
            paged += row.id!!
            afterId = row.id!!
        }
        assertEquals(saved.map { it.id }, paged)
        saved.forEach { original ->
            val stored = funnels.findByIdAndExperimentId(original.id!!, experimentId)!!
            assertEquals(original.name, stored.name)
            assertEquals(original.description, stored.description)
            assertEquals(stepsJson, stored.stepsJson)
            assertEquals(at, stored.fromAt)
            assertEquals(at.plusDays(1), stored.untilAt)
            assertEquals(at, stored.createdAt)
            assertEquals(at.plusHours(1), stored.updatedAt)
            assertEquals(0L, stored.version)
            assertNull(funnels.findByIdAndExperimentId(original.id!!, otherId))
            assertTrue(funnels.existsByExperimentIdAndName(experimentId, original.name))
            assertFalse(funnels.existsByExperimentIdAndNameAndIdNot(experimentId, original.name, original.id!!))
        }
        assertFalse(funnels.existsByExperimentIdAndName(experimentId, "CHECKOUT"))
        assertFalse(funnels.existsByExperimentIdAndName(experimentId, "Checkout  "))
        assertTrue(funnels.existsByExperimentIdAndNameAndIdNot(experimentId, names[1], saved[0].id!!))
        assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) {
            funnels.saveAndFlush(SavedFunnelEntity(experiment = experiment, name = names[0], stepsJson = stepsJson,
                windowHours = 24, periodMode = "LAST_7_DAYS"))
        }
        // The same exact name is reusable in another experiment, including a relative period with no fixed dates.
        val relative = funnels.saveAndFlush(SavedFunnelEntity(experiment = other, name = names[0], stepsJson = stepsJson,
            windowHours = 720, periodMode = "LAST_30_DAYS", createdAt = at))
        assertNull(funnels.findById(relative.id!!).orElseThrow().fromAt)
        assertNull(funnels.findById(relative.id!!).orElseThrow().untilAt)

        // The existing analysis accepts midnight at the epoch, before MySQL TIMESTAMP's first representable second.
        val epoch = LocalDateTime.of(1970, 1, 1, 0, 0)
        val epochEnd = epoch.plusDays(1).plusNanos(999999000)
        val epochFunnel = funnels.saveAndFlush(SavedFunnelEntity(experiment = experiment, name = "epoch boundary",
            stepsJson = stepsJson, windowHours = 24, periodMode = "FIXED", fromAt = epoch, untilAt = epochEnd, createdAt = at))
        val storedEpoch = funnels.findById(epochFunnel.id!!).orElseThrow()
        assertEquals(epoch, storedEpoch.fromAt)
        assertEquals(epochEnd, storedEpoch.untilAt)
        context.getBean(javax.sql.DataSource::class.java).connection.use { connection ->
            connection.prepareStatement("SELECT from_at, until_at FROM saved_funnels WHERE id = ?").use { query ->
                query.setLong(1, epochFunnel.id!!)
                query.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals(epoch, rows.getObject(1, LocalDateTime::class.java))
                    assertEquals(epochEnd, rows.getObject(2, LocalDateTime::class.java))
                }
            }
        }

        val current = funnels.findById(saved[0].id!!).orElseThrow()
        val stale = funnels.findById(saved[0].id!!).orElseThrow()
        current.description = "updated"
        current.updatedAt = at.plusHours(2)
        val updated = funnels.saveAndFlush(current)
        assertEquals(1L, updated.version)
        assertEquals(at, updated.createdAt)
        stale.description = "stale overwrite"
        assertThrows(org.springframework.orm.ObjectOptimisticLockingFailureException::class.java) {
            funnels.saveAndFlush(stale)
        }
        assertEquals("updated", funnels.findById(updated.id!!).orElseThrow().description)
        context.getBean(javax.sql.DataSource::class.java).connection.use { connection ->
            connection.prepareStatement("SELECT UNIX_TIMESTAMP(from_at) * 1000000, UNIX_TIMESTAMP(until_at) * 1000000, " +
                "UNIX_TIMESTAMP(created_at) * 1000000, UNIX_TIMESTAMP(updated_at) * 1000000 FROM saved_funnels WHERE id = ?").use { query ->
                query.setLong(1, updated.id!!)
                query.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    listOf(at, at.plusDays(1), at, at.plusHours(2)).forEachIndexed { index, value ->
                        val instant = value.toInstant(ZoneOffset.UTC)
                        assertEquals(instant.epochSecond * 1_000_000 + instant.nano / 1000, rows.getLong(index + 1))
                    }
                }
            }
        }
        experiments.deleteById(experimentId)
        assertTrue(funnels.findByExperimentIdOrderByIdAsc(experimentId, all).isEmpty())
        assertNotNull(funnels.findByIdAndExperimentId(relative.id!!, otherId))
    }

    private fun verifyJourneys(context: org.springframework.context.ConfigurableApplicationContext) {
        val impressions = context.getBean(ImpressionLogRepository::class.java)
        val conversions = context.getBean(ConversionLogRepository::class.java)
        val journeys = context.getBean(UserJourneyRepository::class.java)
        val at = LocalDateTime.of(2026, 1, 1, 0, 0, 0, 123456000)
        val names = listOf("Case", "case", "Case ", "한글", "\uE000", "\uD83D\uDE00")
        // Long variants sharing the indexed prefix must still be separate identities.
        val variants = listOf("A", "A ", "x".repeat(191) + "a", "x".repeat(191) + "b")
        for (name in names) for (variant in variants) {
            val shown = impressions.saveAndFlush(ImpressionLogEntity(experimentKey = "native-journey", userId = name, variant = variant, timestamp = at))
            conversions.saveAndFlush(ConversionLogEntity(experimentKey = "native-journey", userId = name, variant = variant,
                eventName = "purchase", timestamp = at, impressionId = shown.id!!))
        }
        val rows = journeys.users("native-journey", at, at.plusDays(1), "purchase", null, null, "ALL", null, null, 100)
        assertEquals(names.size * variants.size, rows.size)
        rows.forEach { assertEquals(at, it.firstAt); assertEquals(1L, it.goals); assertEquals(0L, it.excluded) }
        val paged = mutableListOf<Pair<String, String>>()
        var cursor: JourneyUserRow? = null
        do {
            val next = journeys.users("native-journey", at, at.plusDays(1), "purchase", null, null, "ALL", cursor?.userId, cursor?.variant, 1)
            cursor = next.firstOrNull()
            next.forEach { paged += it.userId to it.variant }
        } while (cursor != null)
        assertEquals(rows.map { it.userId to it.variant }, paged)
        var patternCursor: JourneyPatternEventRow? = null
        val patternEvents = mutableListOf<JourneyPatternEventRow>()
        do {
            val next = conversions.findJourneyPatternEvents("native-journey", at, at.plusDays(1), null,
                patternCursor?.userId.orEmpty(), patternCursor?.variant.orEmpty(), patternCursor?.timestamp ?: at,
                patternCursor?.id ?: 0L, org.springframework.data.domain.PageRequest.of(0, 1))
            patternCursor = next.firstOrNull()
            patternEvents += next
        } while (patternCursor != null)
        assertEquals(rows.map { it.userId to it.variant }, patternEvents.map { it.userId to it.variant })
        assertTrue(patternEvents.all { it.timestamp.isEqual(at) })
        assertTrue(patternEvents.all { it.afterCursor })
        val exactPatterns = conversions.findJourneyPatternEvents("native-journey", at, at.plusDays(1), variants.last(),
            "", "", at, 0L, org.springframework.data.domain.PageRequest.of(0, 100))
        assertEquals(names.toSet(), exactPatterns.map { it.userId }.toSet())
        assertTrue(exactPatterns.all { it.variant == variants.last() })
        val afterPrivateUse = conversions.findJourneyPatternEvents("native-journey", at, at.plusDays(1), variants.last(),
            "", "", at, 0L, org.springframework.data.domain.PageRequest.of(0, 100), "\uE000")
        assertEquals(names.toSet(), afterPrivateUse.map { it.userId }.toSet(), "Cursor annotates complete histories without filtering them")
        assertEquals(listOf("\uD83D\uDE00"), afterPrivateUse.filter { it.afterCursor }.map { it.userId },
            "Page cursor must follow MySQL code point collation rather than Kotlin UTF-16 comparison")
        val afterMissing = conversions.findJourneyPatternEvents("native-journey", at, at.plusDays(1), variants.last(),
            "", "", at, 0L, org.springframework.data.domain.PageRequest.of(0, 100), "Case!")
        assertEquals(setOf("case", "한글", "\uE000", "\uD83D\uDE00"), afterMissing.filter { it.afterCursor }.map { it.userId }.toSet())
        val first = journeys.logs("native-journey", "Case ", "A ", at, at.plusDays(1), null, null, null, 1).single()
        assertEquals(0, first.kind); assertEquals(at, first.timestamp)
        val second = journeys.logs("native-journey", "Case ", "A ", at, at.plusDays(1), first.timestamp, first.kind, first.id, 1).single()
        assertEquals(1, second.kind); assertEquals(at, second.timestamp); assertEquals(1, second.attribution)
    }

    private fun verifyConcurrentEnrollment(context: org.springframework.context.ConfigurableApplicationContext) {
        val definition = requireNotNull(context.getBean(LoadExperimentPort::class.java).loadExperiment("native-analysis"))
        val recorder = context.getBean(RecordImpressionPort::class.java)
        val impressions = context.getBean(ImpressionLogRepository::class.java)
        val observations = context.getBean(AnalysisObservationRepository::class.java)
        val workers = 6
        val dataSource = context.getBean(javax.sql.DataSource::class.java) as com.zaxxer.hikari.HikariDataSource
        val previousMaximum = dataSource.maximumPoolSize
        val transaction = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java))
        val start = CyclicBarrier(workers)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            dataSource.maximumPoolSize = workers
            // The fixture starts with a one-connection pool. Grow it before all workers wait at the barrier.
            val warmup = mutableListOf<Connection>()
            try {
                repeat(workers) { warmup.add(dataSource.connection) }
            } finally {
                warmup.forEach { it.close() }
            }
            val jobs = List(workers) {
                pool.submit<Long> {
                    requireNotNull(transaction.execute {
                        // Give every worker its own transaction before racing for the same missing row.
                        start.await(10, TimeUnit.SECONDS)
                        recorder.recordImpression(definition, "A", "simultaneous")
                    })
                }
            }
            val ids = jobs.map { it.get(20, TimeUnit.SECONDS) }
            val visits = impressions.findAllById(ids)
            assertEquals(workers, visits.size)
            val row = observations.findAll().single { it.userId == "simultaneous" }
            assertNull(row.invalidReason)
            assertEquals(visits.minOf { it.timestamp }, row.exposedAt)
            assertEquals(row.exposedAt, visits.single { it.id == row.exposureId }.timestamp)
            val store = context.getBean(RemoteExposureStore::class.java)
            val batch = List(12) { i ->
                RemoteExposure("native-analysis", if (i % 2 == 0) "A" else "B", "remote-$i", definition.window)
            }
            val grouped = store.insert(batch)
            val saved = impressions.findAllById(grouped).associateBy { it.id }
            val enrolled = observations.findAll().associateBy { it.userId }
            for ((i, exposure) in batch.withIndex()) {
                assertEquals(exposure.user, saved.getValue(grouped[i]).userId)
                assertEquals(exposure.at, saved.getValue(grouped[i]).timestamp)
                assertEquals(exposure.variant, saved.getValue(grouped[i]).variant)
                assertEquals(grouped[i], enrolled.getValue(exposure.user).exposureId)
            }
            // One multi-row statement may contain a repeat visit, a late earlier visit and a conflicting variant.
            val first = batch.first()
            val earlier = first.copy(at = first.at.minusSeconds(2))
            val repeated = store.insert(listOf(first.copy(at = first.at.plusSeconds(3)), earlier, batch.last().copy(variant = "A")))
            val initial = enrolled.getValue(first.user)
            val updated = observations.findById(initial.id).orElseThrow()
            assertEquals(repeated[1], updated.exposureId)
            assertEquals(earlier.at, updated.exposedAt)
            assertEquals(initial.outcomeEndsAt.minusSeconds(2), updated.outcomeEndsAt)
            assertEquals(initial.maturesAt.minusSeconds(2), updated.maturesAt)
            val conflict = observations.findById(enrolled.getValue(batch.last().user).id).orElseThrow()
            assertEquals(grouped.last(), conflict.exposureId)
            assertEquals("MULTIPLE_VARIANTS", conflict.invalidReason)
            val finalization = context.getBean(ObservationFinalizationStore::class.java)
            // A concurrent finalizer can read an unrelated event, but must wait for a goal conversion's commit.
            val tracker = context.getBean(TrackConversionService::class.java)
            fun tryFinalizationLock() {
                dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    try {
                        connection.prepareStatement("SELECT id FROM analysis_observations WHERE id = ? FOR UPDATE NOWAIT").use {
                            it.setString(1, updated.id)
                            it.executeQuery().use { result -> assertTrue(result.next()) }
                        }
                    } finally {
                        connection.rollback()
                    }
                }
            }
            transaction.executeWithoutResult { status ->
                val goal = TrackConversionCommand(first.user, first.key, "purchase", setOf("A", "B"),
                    ExposureReference(grouped.first(), first.variant))
                val other = goal.copy(eventName = "Purchase")
                assertEquals(TrackConversionResult.Recorded(other, first.variant), tracker.trackConversion(other))
                tryFinalizationLock()
                assertEquals(TrackConversionResult.Recorded(goal, first.variant), tracker.trackConversion(goal))
                assertEquals(3572, assertThrows(SQLException::class.java) { tryFinalizationLock() }.errorCode)
                assertEquals(1L, finalization.totals(listOf(updated.id)).single().orders)
                status.setRollbackOnly()
            }
            tryFinalizationLock()
            val due = batch.map { enrolled.getValue(it.user).id }
            val cutoff = enrolled.getValue(batch.last().user).maturesAt.plusSeconds(1)
            transaction.executeWithoutResult { status ->
                val locked = finalization.lockDue(due, cutoff)
                assertEquals(due.toSet(), locked.toSet())
                assertTrue(finalization.totals(locked).all { it.orders == 0L })
                val values = due.mapIndexed { index, id ->
                    when (index) {
                        0 -> FinalizedOutcome(id, Long.MAX_VALUE)
                        1 -> FinalizedOutcome(id, null, "REVENUE_OUT_OF_RANGE")
                        2 -> FinalizedOutcome(id, null, "MISSING_OR_MIXED_CURRENCY")
                        else -> FinalizedOutcome(id, index.toLong())
                    }
                }
                finalization.complete(values, cutoff)
                assertTrue(finalization.lockDue(due, cutoff).isEmpty())
                val frozen = observations.findAllById(due).associateBy { it.id }
                for (expected in values) {
                    val actual = frozen.getValue(expected.id)
                    assertEquals(cutoff, actual.finalizedAt)
                    assertEquals(expected.value, actual.outcomeValue)
                    assertEquals(expected.invalidReason ?: if (expected.id == conflict.id) "MULTIPLE_VARIANTS" else null,
                        actual.invalidReason)
                }
                status.setRollbackOnly()
            }
            assertNull(observations.findById(conflict.id).orElseThrow().finalizedAt)
            // The invalid observation must roll back all generated impressions in its transaction.
            val count = impressions.count()
            assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) {
                store.insert(listOf(batch.first(), batch.last().copy(window = definition.window!!.copy(experimentId = -1))))
            }
            assertEquals(count, impressions.count())
            // Hold the observation after its impression is inserted, so a failed write must roll both back.
            val metrics = context.getBean(io.micrometer.core.instrument.MeterRegistry::class.java)
            fun waitForGauge(name: String) {
                val gauge = metrics.get("prism.assignment.$name").gauge()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (gauge.value() == 0.0 && System.nanoTime() < deadline) Thread.sleep(1)
                assertEquals(1.0, gauge.value(), name)
            }
            dataSource.connection.use { blocker ->
                blocker.autoCommit = false
                try {
                    blocker.prepareStatement("SELECT id FROM analysis_observations WHERE id=? FOR UPDATE").use {
                        it.setString(1, row.id)
                        it.executeQuery().use { rows -> assertTrue(rows.next()) }
                    }
                    val blocked = pool.submit<Long> { recorder.recordImpression(definition, "A", "simultaneous") }
                    waitForGauge("writers")
                    val queued = pool.submit<Long> { recorder.recordImpression(definition, "A", "must-expire") }
                    waitForGauge("queued")
                    assertEquals(Rejection.QUEUE_FULL, assertThrows(AssignmentBusy::class.java) {
                        recorder.recordImpression(definition, "A", "must-reject")
                    }.reason)
                    val expired = assertThrows(ExecutionException::class.java) { queued.get(3, TimeUnit.SECONDS) }
                    assertEquals(Rejection.QUEUE_TIMEOUT, (expired.cause as AssignmentBusy).reason)
                    val timedOut = assertThrows(ExecutionException::class.java) { blocked.get(8, TimeUnit.SECONDS) }
                    assertTrue(timedOut.cause is AssignmentBusy, timedOut.cause.toString())
                    assertEquals(Rejection.WRITE_CONTENTION, (timedOut.cause as AssignmentBusy).reason)
                } finally {
                    blocker.rollback()
                }
            }
            assertEquals(count, impressions.count())
            recorder.recordImpression(definition, "B", "simultaneous")
            assertEquals(count + 1, impressions.count())
            assertEquals("MULTIPLE_VARIANTS", observations.findById(row.id).orElseThrow().invalidReason)
        } finally {
            pool.shutdownNow()
            dataSource.maximumPoolSize = previousMaximum
        }
    }

    private fun verifyAdvancedAnalysis(context: org.springframework.context.ConfigurableApplicationContext) {
        val experiments = context.getBean(ExperimentRepository::class.java)
        val plans = context.getBean(AnalysisPlanRepository::class.java)
        val observations = context.getBean(AnalysisObservationRepository::class.java)
        val ingestion = context.getBean(EventIngestionService::class.java)
        val experiment = experiments.saveAndFlush(ExperimentEntity(key = "native-analysis", description = "", goalEventName = "purchase",
            status = ExperimentStatus.ACTIVE, configurationLocked = true).apply {
            addVariant(VariantEntity(name = "A", weight = 50)); addVariant(VariantEntity(name = "B", weight = 50))
        })
        val before = LocalDateTime.of(2026, 9, 12, 0, 0)
        plans.saveAndFlush(AnalysisPlanEntity(experiment.id!!, "A", 1, 1, "{\"device\":[\"Mobile\",\"mobile\"]}", true, before, before, revenueCurrency = "USD"))
        for (user in listOf("Case", "case", "Case ")) {
            val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", user, "native-analysis", "A",
                "2026-09-13T00:00:00.123456Z", "a".repeat(64), analysis = ExposureAnalysisContext(mapOf("device" to "Mobile"),
                    0.0, "2026-09-11T00:00:00Z"))
            assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(exposure)).results.single().status)
            assertEquals(EventStatus.DUPLICATE, ingestion.ingest(listOf(exposure)).results.single().status)
            val row = observations.findAll().single { it.userId == user }
            assertEquals(0.0, row.baselineValue)
            assertEquals(123456000, row.exposedAt.nano)
            assertEquals(2, row.maturesAt.hour)
            assertNull(row.finalizationRetryAt)
            assertEquals(0, row.finalizationAttempts)
            row.finalizationRetryAt = row.maturesAt.plusSeconds(30)
            row.finalizationAttempts = 1
            observations.saveAndFlush(row)
            val retried = observations.findById(row.id).orElseThrow()
            assertEquals(row.finalizationRetryAt, retried.finalizationRetryAt)
            assertEquals(1, retried.finalizationAttempts)
            row.finalizationRetryAt = null
            row.finalizationAttempts = 0
            row.outcomeValue = 0; row.finalizedAt = row.maturesAt
            observations.saveAndFlush(row)
            val late = exposure.copy(eventId = UUID.randomUUID().toString(), type = "conversion", analysis = null,
                timestamp = "2026-09-13T00:00:01.123456Z", eventName = "purchase", exposureEventId = exposure.eventId,
                extensions = mapOf(Revenue.FIELD to Revenue(3210, "USD").metadata()))
            assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(late)).results.single().status)
            assertEquals("LATE_CONVERSION_AFTER_FINALIZATION", observations.findById(row.id).orElseThrow().invalidReason)
            val outcomes = context.getBean(ConversionLogRepository::class.java)
            val store = context.getBean(ObservationFinalizationStore::class.java)
            val sales = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java)).execute {
                store.totals(listOf(row.id)).single()
            }!!
            assertEquals(3210L, sales.gross.longValueExact())
            assertEquals(1L, sales.priced)
            assertEquals(0L, sales.refunded.longValueExact())
            assertEquals(1, outcomes.countWindowConversions("native-analysis", user, "A", "purchase", row.exposedAt, row.outcomeEndsAt))
            assertEquals(0, outcomes.countWindowConversions("native-analysis", user, "A", "purchase", row.exposedAt, row.exposedAt.plusSeconds(1)))
        }
        assertEquals(3, observations.count())
        context.getBean(javax.sql.DataSource::class.java).connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT UNIX_TIMESTAMP(exposed_at) * 1000000 FROM analysis_observations LIMIT 1").use {
                    assertTrue(it.next())
                    val instant = Instant.parse("2026-09-13T00:00:00.123456Z")
                    assertEquals(instant.epochSecond * 1_000_000 + instant.nano / 1000, it.getLong(1))
                }
            }
        }
        // JDBC precision and server TIMESTAMP(6) rounding must agree with late-event guards.
        val precise = ClientEvent(UUID.randomUUID().toString(), "exposure", "precision", "native-analysis", "A",
            "2026-09-13T00:00:00.123456789Z", "a".repeat(64))
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(precise)).results.single().status)
        val precisionRow = observations.findAll().single { it.userId == "precision" }
        val persisted = context.getBean(ImpressionLogRepository::class.java).findByEventId(precise.eventId)!!
        assertEquals(persisted.timestamp, precisionRow.exposedAt)
        precisionRow.outcomeValue = 0; precisionRow.finalizedAt = precisionRow.maturesAt
        observations.saveAndFlush(precisionRow)
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(precise.copy(eventId = UUID.randomUUID().toString()))).results.single().status)
        assertNull(observations.findById(precisionRow.id).orElseThrow().invalidReason)
        val edge = precise.copy(eventId = UUID.randomUUID().toString(), type = "conversion", eventName = "purchase",
            exposureEventId = precise.eventId, timestamp = precisionRow.outcomeEndsAt.toInstant(ZoneOffset.UTC).minusNanos(1).toString())
        assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(edge)).results.single().status)
        val inWindow = context.getBean(ConversionLogRepository::class.java).countWindowConversions("native-analysis", "precision", "A", "purchase",
            precisionRow.exposedAt, precisionRow.outcomeEndsAt)
        assertEquals(if (inWindow > 0) "LATE_CONVERSION_AFTER_FINALIZATION" else null, observations.findById(precisionRow.id).orElseThrow().invalidReason)

        // Exercise the production dialect's AVG and VAR_SAMP with zero-event users and a fractional mean.
        listOf(0L, 0L, 2L).forEachIndexed { index, count ->
            val event = precise.copy(eventId = UUID.randomUUID().toString(), userId = "count-$index", variant = "B")
            assertEquals(EventStatus.ACCEPTED, ingestion.ingest(listOf(event)).results.single().status)
            val sample = observations.findAll().single { it.userId == event.userId }
            sample.outcomeValue = count
            sample.outcomeDenominator = 1
            sample.finalizedAt = sample.maturesAt
            observations.saveAndFlush(sample)
        }
        val ratio = observations.ratioTotals(experiment.id!!).single { it.variant == "B" }
        assertEquals(3L, ratio.contributors)
        assertEquals(listOf(2L, 3L, 4L, 2L, 3L), listOf(ratio.x, ratio.y, ratio.xx, ratio.xy, ratio.yy).map { it.longValueExact() })
        assertEquals(precisionRow.exposedAt, ratio.lastExposure)
        val countGroup = observations.metricOutcomes(experiment.id!!).single { it.variant == "B" }
        assertEquals(3L, countGroup.users)
        assertEquals(2.0 / 3, countGroup.mean!!, 1e-10)
        assertEquals(4.0 / 3, countGroup.variance!!, 1e-10)

        val dataSource = context.getBean(javax.sql.DataSource::class.java) as com.zaxxer.hikari.HikariDataSource
        val previousMaximum = dataSource.maximumPoolSize
        val pool = Executors.newFixedThreadPool(2)
        try {
            dataSource.maximumPoolSize = 4
            val first = precise.copy(eventId = UUID.randomUUID().toString(), userId = "concurrent-analysis",
                timestamp = "2026-09-13T00:00:00Z", analysis = ExposureAnalysisContext(mapOf("device" to "Mobile")))
            val second = first.copy(eventId = UUID.randomUUID().toString(), timestamp = "2026-09-13T00:00:01Z",
                analysis = ExposureAnalysisContext(mapOf("device" to "mobile")))
            val gate = CountDownLatch(2)
            val results = listOf(first, second).map { event -> pool.submit<Pair<ClientEvent, EventStatus>> {
                gate.countDown(); check(gate.await(10, TimeUnit.SECONDS))
                event to ingestion.ingest(listOf(event)).results.single().status
            } }.map { it.get(15, TimeUnit.SECONDS) }
            results.forEach { (event, status) ->
                assertTrue(status in setOf(EventStatus.ACCEPTED, EventStatus.RETRY))
                assertTrue(ingestion.ingest(listOf(event)).results.single().status in setOf(EventStatus.ACCEPTED, EventStatus.DUPLICATE))
            }
            val concurrent = observations.findAll().single { it.userId == "concurrent-analysis" }
            assertEquals(LocalDateTime.of(2026, 9, 13, 0, 0), concurrent.exposedAt)
            assertEquals("{\"device\":\"Mobile\"}", concurrent.segmentsJson)
            assertNull(concurrent.invalidReason)
        } finally { pool.shutdownNow(); dataSource.maximumPoolSize = previousMaximum }

        val basketId = experiments.saveAndFlush(ExperimentEntity(key = "native-basket", description = "",
            goalEventName = "purchase", status = ExperimentStatus.ACTIVE, configurationLocked = true).apply {
            addVariant(VariantEntity(name = "A", weight = 50)); addVariant(VariantEntity(name = "B", weight = 50))
        }).id!!
        val formula = CustomMetric("주문당 상품 수", MetricNumerator.ITEMS, MetricDenominator.VALID_ORDERS)
        plans.saveAndFlush(AnalysisPlanEntity(basketId, "A", 1, 1, createdAt = before,
            primaryMetric = PrimaryMetric.CUSTOM, revenueCurrency = "USD", customMetric = formula))
        assertEquals(formula, plans.findById(basketId).orElseThrow().customMetric)
        val visit = precise.copy(eventId = UUID.randomUUID().toString(), experimentKey = "native-basket")
        fun payment(money: Revenue) = visit.copy(eventId = UUID.randomUUID().toString(), type = "conversion",
            eventName = "purchase", exposureEventId = visit.eventId, timestamp = "2026-09-13T00:01:00Z",
            extensions = mapOf(Revenue.FIELD to money.metadata()))
        val paid = payment(Revenue(2500, "USD", itemCount = 3))
        val voided = payment(Revenue(200, "USD", itemCount = 2))
        assertTrue(ingestion.ingest(listOf(visit, paid, voided, payment(Revenue(100, "USD", paid.eventId)),
            payment(Revenue(50, "USD", paid.eventId)), payment(Revenue(200, "USD", voided.eventId))))
            .results.all { it.status == EventStatus.ACCEPTED })
        val basket = observations.findAll().single { it.experimentId == basketId }
        val store = context.getBean(ObservationFinalizationStore::class.java)
        TransactionTemplate(context.getBean(PlatformTransactionManager::class.java)).executeWithoutResult {
            val totals = store.totals(store.lockDue(listOf(basket.id), basket.maturesAt)).single()
            assertEquals(350L, totals.refunded.longValueExact())
            assertEquals(2700L, totals.gross.longValueExact())
            assertEquals(3L, totals.items.longValueExact())
            assertEquals(1L, totals.validOrders)
            store.complete(listOf(FinalizedOutcome(basket.id, totals.items.longValueExact(),
                denominator = totals.validOrders)), basket.maturesAt)
        }
        assertEquals(1L, observations.findById(basket.id).orElseThrow().outcomeDenominator)
    }

    private fun verifyScale(context: org.springframework.context.ConfigurableApplicationContext) {
        val policy = context.getBean(PopulationPolicyRepository::class.java)
        policy.saveAndFlush(PopulationPolicyEntity(holdoutKey = "permanent", holdoutBasisPoints = 500))
        val layers = context.getBean(ExperimentLayerRepository::class.java)
        layers.saveAndFlush(ExperimentLayerEntity("checkout-layer", "Native layer"))
        val experiments = context.getBean(ExperimentRepository::class.java)
        val layered = experiments.saveAndFlush(ExperimentEntity(key = "native-layer", description = "",
            layerKey = "checkout-layer", layerStart = 0, layerEnd = 5000, stickyBucketing = true, goalEventName = "purchase"))
        assertEquals(5000, experiments.findById(layered.id!!).orElseThrow().layerAllocation()!!.end)
        val sticky = context.getBean(io.github.silbaram.prism.api.traffic.application.service.StickyAssignmentService::class.java)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val gate = CountDownLatch(4)
            val results = (1..4).map { index -> pool.submit<String> {
                gate.countDown(); check(gate.await(5, TimeUnit.SECONDS))
                sticky.choose("native-layer", "concurrent", "variant-$index")
            } }.map { it.get(15, TimeUnit.SECONDS) }
            assertEquals(1, results.toSet().size)
            assertEquals(results.first(), sticky.choose("native-layer", "concurrent", "replacement"))
            assertEquals("B", sticky.choose("native-layer", "Concurrent", "B"))
        } finally { pool.shutdownNow() }
        val ingestion = context.getBean(EventIngestionService::class.java)
        val population = context.getBean(PopulationExposureRepository::class.java)
        val outcomes = context.getBean(PopulationConversionRepository::class.java)
        val dataSource = context.getBean(javax.sql.DataSource::class.java)
        listOf("Case", "case", "Case ").forEach { user ->
            val cohort = if (policy.findById(1).orElseThrow().toDomain().excludes(user)) "HOLDOUT" else "ELIGIBLE"
            val exposure = ClientEvent(UUID.randomUUID().toString(), "population_exposure", user, "permanent", cohort,
                "2026-09-13T00:00:00.123456Z", "a".repeat(64))
            val conversion = exposure.copy(eventId = UUID.randomUUID().toString(), type = "population_conversion",
                timestamp = "2026-09-13T00:00:01.123456Z", eventName = "purchase", exposureEventId = exposure.eventId)
            assertEquals(EventStatus.RETRY, ingestion.ingest(listOf(conversion)).results.single().status)
            assertTrue(ingestion.ingest(listOf(conversion, exposure)).results.all { it.status == EventStatus.ACCEPTED })
            assertTrue(ingestion.ingest(listOf(exposure, conversion)).results.all { it.status == EventStatus.DUPLICATE })
            dataSource.connection.use { connection ->
                connection.prepareStatement("SELECT UNIX_TIMESTAMP(occurred_at) * 1000000 FROM population_exposures WHERE event_id = ?").use { query ->
                    query.setString(1, exposure.eventId)
                    query.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        val instant = Instant.parse(exposure.timestamp)
                        assertEquals(instant.epochSecond * 1_000_000 + instant.nano / 1000, rows.getLong(1))
                    }
                }
            }
        }
        assertEquals(3L, population.users("permanent").sumOf { it[1] as Long })
        assertEquals(3L, outcomes.outcomes("permanent").sumOf { it[2] as Long })
        assertTrue(population.users("Permanent").isEmpty())
        val storage = context.getBean(io.github.silbaram.prism.api.pipeline.PipelineStorage::class.java)
        val inbox = context.getBean(PipelineInboxRepository::class.java)
        val outbox = context.getBean(PipelineOutboxRepository::class.java)
        val event = ClientEvent(UUID.randomUUID().toString(), "exposure", "pipeline-native", "native-layer", "A",
            "2026-09-13T00:00:00.123456Z", "a".repeat(64))
        val json = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().writeValueAsString(event)
        storage.receive(json); storage.receive(json)
        assertEquals(1L, inbox.count())
        storage.process(inbox.findAll().single().id)
        assertEquals("DONE", inbox.findAll().single().status)
        storage.receive("malformed")
        val deadLetter = outbox.findAll().single()
        assertThrows(IllegalStateException::class.java) { storage.publish(deadLetter.id) { error("Unavailable") } }
        assertEquals(1L, outbox.count())
        storage.publish(deadLetter.id) { assertEquals("DEAD_LETTER", it.kind) }
        assertEquals(0L, outbox.count())
    }

    private fun verifyOccurrenceOrder(service: EventIngestionService, lookup: LoadImpressionPort,
        impressions: ImpressionLogRepository, dataSource: javax.sql.DataSource) {
        val older = ClientEvent(UUID.randomUUID().toString(), "exposure", "delayed", "checkout", "A",
            "2026-09-13T00:00:00.100123Z", "a".repeat(64))
        val newer = older.copy(eventId = UUID.randomUUID().toString(), variant = "B", timestamp = "2026-09-13T00:00:00.900123Z")
        assertTrue(service.ingest(listOf(newer, older)).results.all { it.status == EventStatus.ACCEPTED })
        assertEquals(900123000, impressions.findByEventId(newer.eventId)!!.timestamp.nano)
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT UNIX_TIMESTAMP(timestamp) * 1000000 FROM log_impression WHERE event_id = ?").use { query ->
                query.setString(1, newer.eventId)
                query.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    val instant = Instant.parse(newer.timestamp)
                    assertEquals(instant.epochSecond * 1_000_000 + instant.nano / 1000, rows.getLong(1),
                        "Stored instant must preserve the SDK's UTC timestamp")
                }
            }
        }
        assertEquals(newer.eventId, lookup.loadLatestOccurredImpression("delayed", "checkout")!!.eventId)
        assertEquals(older.eventId, lookup.loadLatestImpression("delayed", "checkout")!!.eventId)
        val tieHigh = newer.copy(eventId = "20000000-0000-0000-0000-000000000001", userId = "tie")
        val tieLow = tieHigh.copy(eventId = "10000000-0000-0000-0000-000000000001", variant = "A")
        assertTrue(service.ingest(listOf(tieHigh, tieLow)).results.all { it.status == EventStatus.ACCEPTED })
        assertEquals(tieHigh.eventId, lookup.loadLatestOccurredImpression("tie", "checkout")!!.eventId)
    }

    private fun verifyEventIngestion(service: EventIngestionService, impressions: ImpressionLogRepository,
        conversions: ConversionLogRepository) {
        val exposure = ClientEvent(UUID.randomUUID().toString(), "exposure", "batch-user", "checkout", "A",
            Instant.now().toString(), "a".repeat(64))
        val conversion = ClientEvent(UUID.randomUUID().toString(), "conversion", exposure.userId, "checkout", "A",
            Instant.now().minusSeconds(60).toString(), exposure.configVersion, "purchase", exposure.eventId)
        assertEquals(EventStatus.RETRY, service.ingest(listOf(conversion)).results.single().status)
        assertEquals(listOf(EventStatus.ACCEPTED, EventStatus.ACCEPTED),
            service.ingest(listOf(conversion, exposure)).results.map { it.status })
        assertEquals(listOf(EventStatus.DUPLICATE, EventStatus.DUPLICATE),
            service.ingest(listOf(conversion, exposure)).results.map { it.status })
        val recorded = conversions.findAll().single { it.eventId == conversion.eventId }
        assertEquals(impressions.findByEventId(exposure.eventId)!!.id, recorded.impressionId)
        assertEquals(EventStatus.REJECTED, service.ingest(listOf(exposure.copy(userId = "Batch-user"))).results.single().status)
        assertEquals(EventStatus.REJECTED, service.ingest(listOf(conversion.copy(eventId = exposure.eventId,
            exposureEventId = UUID.randomUUID().toString()))).results.single().status)

        val concurrent = exposure.copy(eventId = UUID.randomUUID().toString(), userId = "concurrent")
        val gate = CountDownLatch(4)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map { pool.submit<EventStatus> {
                gate.countDown(); check(gate.await(5, TimeUnit.SECONDS))
                service.ingest(listOf(concurrent)).results.single().status
            } }
            val statuses = futures.map { it.get(15, TimeUnit.SECONDS) }
            assertEquals(1, statuses.count { it == EventStatus.ACCEPTED })
            assertTrue(statuses.all { it in setOf(EventStatus.ACCEPTED, EventStatus.DUPLICATE, EventStatus.RETRY) })
            assertEquals(EventStatus.DUPLICATE, service.ingest(listOf(concurrent)).results.single().status)
            assertEquals(1, impressions.findAll().count { it.eventId == concurrent.eventId })
        } finally { pool.shutdownNow() }
    }

    private fun assertExactCollations(connection: Connection) {
        val expected = mapOf("experiments" to setOf("experiment_key", "goal_event_name", "layer_key"),
            "variants" to setOf("name"), "log_impression" to setOf("experiment_key", "variant", "user_id", "event_id"),
            "log_conversion" to setOf("experiment_key", "variant", "user_id", "event_name", "event_id"),
            "event_receipts" to setOf("event_id", "payload_hash", "config_version"),
            "experiment_changes" to setOf("experiment_key"), "experiment_guardrails" to setOf("event_name"),
            "guardrail_rules" to setOf("event_name", "control_variant"),
            "guardrail_alerts" to setOf("variant", "control_variant", "open_variant"),
            "event_definitions" to setOf("event_name"),
            "saved_funnels" to setOf("name"),
            "analysis_plans" to setOf("control_variant"), "analysis_observations" to setOf("id", "user_id", "variant"),
            "population_policy" to setOf("holdout_key"), "experiment_layers" to setOf("layer_key"),
            "sticky_assignments" to setOf("id", "experiment_key", "user_id", "variant"),
            "pipeline_inbox" to setOf("id", "event_id"), "pipeline_outbox" to setOf("id"),
            "population_exposures" to setOf("event_id", "cohort_key", "user_id", "variant"),
            "population_conversions" to setOf("event_id", "cohort_key", "user_id", "variant", "event_name", "exposure_event_id"))
        val checked = mutableSetOf<Pair<String, String>>()
        connection.createStatement().use { sql ->
            sql.executeQuery("SELECT TABLE_NAME, COLUMN_NAME, COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()").use { rows ->
                while (rows.next()) {
                    val table = rows.getString(1)
                    val column = rows.getString(2)
                    if (column in expected[table].orEmpty()) {
                        assertEquals("utf8mb4_0900_bin", rows.getString(3), "$table.$column")
                        checked.add(table to column)
                    }
                }
            }
        }
        assertEquals(expected.flatMap { (table, columns) -> columns.map { table to it } }.toSet(), checked)
    }

    private fun scalar(connection: Connection, query: String): Long = connection.createStatement().use { sql ->
        sql.executeQuery(query).use { rows -> check(rows.next()); rows.getLong(1) }
    }
}
