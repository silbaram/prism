package com.prism.admin.service

import io.github.silbaram.prism.admin.exception.InvalidVariantWeightException
import io.github.silbaram.prism.admin.service.ExperimentService
import io.github.silbaram.prism.admin.service.dto.ExperimentCreateDto
import io.github.silbaram.prism.admin.service.dto.VariantDto
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.VariantEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentChangeRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ImpressionLogRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify

/**
 * ExperimentService 단위 테스트
 *
 * 이 테스트 클래스는 실험 생성 및 관리 로직을 검증합니다.
 * 주요 테스트 항목:
 * 1. 실험 생성 성공 케이스:
 *    - 정상적인 가중치(합 100)를 가진 변형 목록으로 실험 생성 시, 상태가 DRAFT이고 변형이 올바르게 저장되는지 확인합니다.
 *    - ExperimentRepository의 save 메서드가 호출되는지 검증합니다.
 * 2. 유효성 검사 실패 케이스:
 *    - 변형 가중치의 합이 100이 아닐 경우 InvalidVariantWeightException이 발생하는지 확인합니다.
 *    - 예외 발생 시 저장 로직이 실행되지 않음을 검증합니다.
 */
class ExperimentServiceTest : FunSpec({

    val experimentRepository = mockk<ExperimentRepository>(relaxed = true)
    val changes = mockk<ExperimentChangeRepository>(relaxed = true)
    val impressions = mockk<ImpressionLogRepository>(relaxed = true)
    val experimentService = ExperimentService(experimentRepository, changes, impressions, mockk<io.github.silbaram.prism.admin.service.PopulationService>(relaxed = true),
        mockk<io.github.silbaram.prism.admin.service.FeatureDefinitionService>(), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(),
        mockk(), mockk(relaxed = true), mockk(relaxed = true), io.github.silbaram.prism.admin.security.AdminDeployment())

    beforeTest {
        clearMocks(experimentRepository, changes, impressions)
        every { changes.save(any()) } answers { firstArg() }
    }

    test("새 실험을 만들고 변형을 저장한다") {
        val createDto = ExperimentCreateDto(
            key = "test-exp",
            description = "Test Description",
            goalEventName = "purchase",
            variants = listOf(VariantDto("A", 50), VariantDto("B", 50))
        )

        every { experimentRepository.findByKey("test-exp") } returns null
        val savedEntity = slot<ExperimentEntity>()
        every { experimentRepository.save(capture(savedEntity)) } answers { savedEntity.captured.let {
            ExperimentEntity(id = 1, key = it.key, description = it.description, goalEventName = it.goalEventName,
                status = it.status, variants = it.variants, targetingRules = it.targetingRules)
        } }

        val created = experimentService.createExperiment(createDto)

        created.goalEventName shouldBe "purchase"
        created.key shouldBe "test-exp"
        created.status shouldBe ExperimentStatus.DRAFT
        created.variants.shouldHaveSize(2)
        created.variants.map { it.name }.shouldContainExactly("A", "B")
    }

    test("가중치 합이 100이 아니면 예외를 던진다") {
        every { experimentRepository.findByKey("invalid-weight") } returns null

        val createDto = ExperimentCreateDto(
            key = "invalid-weight",
            description = "Desc",
            goalEventName = "purchase",
            variants = listOf(VariantDto("A", 30), VariantDto("B", 30))
        )

        shouldThrow<InvalidVariantWeightException> {
            experimentService.createExperiment(createDto)
        }

        verify(exactly = 0) { experimentRepository.save(any()) }
    }
    test("update validates weights before mutating the managed entity") {
        val entity = ExperimentEntity(id = 1, key = "e", description = "before", goalEventName = "purchase")
        every { experimentRepository.findForUpdate(1) } returns entity
        val dto = io.github.silbaram.prism.admin.service.dto.ExperimentUpdateDto(
            "e", "after", "signup", ExperimentStatus.ACTIVE, listOf(VariantDto("A", 20)))
        shouldThrow<InvalidVariantWeightException> { experimentService.updateExperiment(1, entity.editVersion, dto) }
        entity.description shouldBe "before"
        entity.goalEventName shouldBe "purchase"
        verify(exactly = 0) { experimentRepository.save(any()) }
    }

    test("negative weights cannot cancel excess weights even when their total is 100") {
        every { experimentRepository.findByKey("e") } returns null
        shouldThrow<InvalidVariantWeightException> {
            experimentService.createExperiment(ExperimentCreateDto("e", "", "purchase",
                listOf(VariantDto("A", -10), VariantDto("B", 110))))
        }
        verify(exactly = 0) { experimentRepository.save(any()) }
    }

    test("create rejects blank goal events and update persists a valid goal") {
        every { experimentRepository.findByKey("e") } returns null
        shouldThrow<IllegalArgumentException> {
            experimentService.createExperiment(ExperimentCreateDto("e", "", "  ", listOf(VariantDto("A", 100))))
        }
        val entity = ExperimentEntity(id = 1, key = "e", description = "", goalEventName = "purchase")
        every { experimentRepository.findForUpdate(1) } returns entity
        every { experimentRepository.save(any()) } answers { firstArg() }
        val updated = experimentService.updateExperiment(1, entity.editVersion,
            io.github.silbaram.prism.admin.service.dto.ExperimentUpdateDto(
                "e", "", "purchase", ExperimentStatus.DRAFT, listOf(VariantDto("A", 100))))
        updated.goalEventName shouldBe "purchase"
    }

    test("create rejects invalid identities and duplicate variant names") {
        listOf(
            ExperimentCreateDto(" ", "", "purchase", listOf(VariantDto("A", 100))),
            ExperimentCreateDto("e", "", "purchase", listOf(VariantDto(" ", 100))),
            ExperimentCreateDto("e", "", "purchase", listOf(VariantDto("A".repeat(256), 100))),
            ExperimentCreateDto("e", "", "purchase", listOf(VariantDto("A", 50), VariantDto("A", 50)))
        ).forEach { dto ->
            shouldThrow<IllegalArgumentException> { experimentService.createExperiment(dto) }
        }
        verify(exactly = 0) { experimentRepository.save(any()) }
    }

    test("update rejects duplicate names before changing a managed experiment") {
        val entity = ExperimentEntity(id = 1, key = "e", description = "before", goalEventName = "purchase").apply {
            addVariant(VariantEntity(name = "A", weight = 100))
        }
        every { experimentRepository.findForUpdate(1) } returns entity
        shouldThrow<IllegalArgumentException> {
            experimentService.updateExperiment(1, entity.editVersion, io.github.silbaram.prism.admin.service.dto.ExperimentUpdateDto(
                "e", "after", "purchase", ExperimentStatus.ACTIVE, listOf(VariantDto("B", 50), VariantDto("B", 50))))
        }
        entity.description shouldBe "before"
        entity.status shouldBe ExperimentStatus.DRAFT
        entity.variants.map { it.name }.shouldContainExactly("A")
        verify(exactly = 0) { experimentRepository.save(any()) }
    }

    test("starting an invalid historical experiment does not activate it") {
        val entity = ExperimentEntity(id = 1, key = "e", description = "", goalEventName = "purchase").apply {
            addVariant(VariantEntity(name = "B", weight = 50))
            addVariant(VariantEntity(name = "B", weight = 50))
        }
        every { experimentRepository.findForUpdate(1) } returns entity
        shouldThrow<IllegalArgumentException> { experimentService.startExperiment(1) }
        entity.status shouldBe ExperimentStatus.DRAFT
        entity.variants[1].name = "C"
        entity.variants[1].weight = 40
        shouldThrow<InvalidVariantWeightException> { experimentService.startExperiment(1) }
        entity.status shouldBe ExperimentStatus.DRAFT
        verify(exactly = 0) { experimentRepository.save(any()) }
    }
})
