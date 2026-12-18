package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.service.FeatureDefinitionService
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.core.model.VisualSlot
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.mvc.support.RedirectAttributes

@Controller
@RequestMapping("/admin/features")
class FeatureDefinitionController(private val features: FeatureDefinitionService) {
    data class Input(val key: String = "", val description: String = "", val parameters: String = "")
    data class Preview(val featureKey: String, val variants: List<PreviewVariant>)
    data class PreviewVariant(val name: String, val settingsJson: String)
    data class PreviewRow(val name: String, val values: Map<String, Any>)

    @ModelAttribute("visualSlots")
    fun visualSlots() = VisualSlot.entries

    @GetMapping
    fun index(model: Model): String {
        model.addAttribute("features", features.list())
        model.addAttribute("featureForm", Input())
        return "experiment/features"
    }

    @PostMapping
    fun register(@ModelAttribute input: Input, redirect: RedirectAttributes): ModelAndView {
        try {
            features.register(input.key, input.description, input.parameters)
        } catch (error: IllegalArgumentException) {
            return ModelAndView("experiment/features", mapOf("featureForm" to input, "features" to features.list(),
                "featureError" to error.message), HttpStatus.BAD_REQUEST)
        }
        redirect.addFlashAttribute("registeredKey", input.key)
        return ModelAndView("redirect:/admin/features")
    }

    @PostMapping("/preview")
    @ResponseBody
    fun preview(@RequestBody request: Preview): ResponseEntity<*> = try {
        require(request.variants.size in 1..256) { "미리 볼 변형을 1–256개 지정하세요." }
        val fields = features.fields(request.featureKey)
        val rows = request.variants.mapIndexed { index, variant ->
            require(variant.name.length <= 255) { "변형 이름은 255자 이하여야 합니다." }
            PreviewRow(variant.name.ifBlank { "변형 ${index + 1}" }, FeatureSettings.resolve(fields, variant.settingsJson))
        }
        ResponseEntity.ok(rows)
    } catch (error: IllegalArgumentException) {
        ResponseEntity.badRequest().body(mapOf("message" to error.message))
    }
}
