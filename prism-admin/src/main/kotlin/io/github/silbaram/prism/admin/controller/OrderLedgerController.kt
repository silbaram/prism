package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.exception.requireValidInput
import io.github.silbaram.prism.admin.service.*
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import java.security.Principal

@Controller
@RequestMapping("/admin/experiments/{id}/ledger")
class OrderLedgerController(private val ledger: OrderLedgerService, private val experiments: ExperimentService) {
    @GetMapping
    fun page(@PathVariable id: Long, @RequestParam(required = false) batch: Long?, model: Model): String {
        val history = ledger.history(id)
        val selected = batch ?: history.firstOrNull()?.id
        model.addAttribute("experiment", experiments.getExperimentById(id))
        model.addAttribute("history", history)
        model.addAttribute("report", selected?.let { ledger.report(id, it) })
        return "experiment/ledger"
    }

    @GetMapping("/template.csv")
    fun template(@PathVariable id: Long): ResponseEntity<String> {
        experiments.getExperimentById(id)
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .header("Content-Disposition", "attachment; filename=prism-orders.csv")
            .body(OrderLedgerCsv.HEADER + "\r\n")
    }

    @PostMapping("/preview")
    fun preview(@PathVariable id: Long, @RequestParam file: MultipartFile, actor: Principal): String {
        requireValidInput(file.size in 1L..OrderLedgerCsv.LIMIT.toLong()) { "CSV 파일은 256KB 이하로 선택하세요." }
        val batch = ledger.preview(id, file.bytes, actor.name)
        return "redirect:/admin/experiments/$id/ledger?batch=$batch"
    }

    @PostMapping("/{batch}/apply")
    fun apply(@PathVariable id: Long, @PathVariable batch: Long, @RequestParam(defaultValue = "false") confirmed: Boolean,
              actor: Principal): String {
        requireValidInput(confirmed) { "원장 대조 결과를 확인하고 반영을 선택하세요." }
        ledger.request(id, batch, actor.name)
        return "redirect:/admin/experiments/$id/ledger?batch=$batch"
    }
}
