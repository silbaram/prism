package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.admin.security.AdminDeployment
import io.github.silbaram.prism.admin.service.ExperimentApprovalService
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ApprovalAction
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ApprovalState
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentApprovalRepository
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*

@Controller
class ApprovalController(private val deployment: AdminDeployment, private val service: ExperimentApprovalService,
                         private val approvals: ExperimentApprovalRepository) {
    @GetMapping("/admin/approvals")
    fun list(model: Model): String {
        requireValidInput(deployment.production)
        model.addAttribute("requests", approvals.findByStateOrderByIdAsc(ApprovalState.PENDING) +
            approvals.findTop50ByStateNotOrderByIdDesc(ApprovalState.PENDING))
        return "experiment/approvals"
    }

    @PostMapping("/admin/experiments/{id}/approval")
    fun request(@PathVariable id: Long, @RequestParam editVersion: Long, @RequestParam action: ApprovalAction,
                @RequestParam(required = false) allocation: Int?): String {
        requireValidInput(action == ApprovalAction.INCREASE || action == ApprovalAction.START)
        service.request(id, editVersion, action, allocation)
        return "redirect:/admin/approvals"
    }

    @PostMapping("/admin/approvals/{id}/decision")
    fun decide(@PathVariable id: Long, @RequestParam outcome: ApprovalState,
               @RequestParam(required = false) comment: String?): String {
        requireValidInput(outcome == ApprovalState.APPROVED || outcome == ApprovalState.REJECTED)
        service.resolve(id, outcome, comment)
        return "redirect:/admin/approvals"
    }

    @PostMapping("/admin/approvals/{id}/cancel")
    fun cancel(@PathVariable id: Long): String {
        service.resolve(id, ApprovalState.CANCELLED, null)
        return "redirect:/admin/approvals"
    }
}
