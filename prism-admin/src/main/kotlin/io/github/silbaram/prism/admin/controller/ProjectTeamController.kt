package io.github.silbaram.prism.admin.controller

import io.github.silbaram.prism.admin.service.ProjectTeamService
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.TeamRole
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.*

@Controller
@RequestMapping("/admin/team")
class ProjectTeamController(private val service: ProjectTeamService) {
    @GetMapping
    fun index(model: Model): String {
        model.addAttribute("access", service.overview())
        return "team"
    }

    @PostMapping("/teams")
    fun create(@RequestParam name: String, @RequestParam role: TeamRole): String {
        service.create(name, role)
        return "redirect:/admin/team"
    }

    @PostMapping("/teams/{id}")
    fun changeRole(@PathVariable id: Long, @RequestParam version: Long, @RequestParam role: TeamRole): String {
        service.changeRole(id, version, role)
        return "redirect:/admin/team"
    }

    @PostMapping("/members")
    fun add(@RequestParam username: String, @RequestParam password: String, @RequestParam teamId: Long): String {
        service.add(username, password, teamId)
        return "redirect:/admin/team"
    }

    @PostMapping("/members/{id}")
    fun update(@PathVariable id: Long, @RequestParam version: Long, @RequestParam teamId: Long,
               @RequestParam enabled: Boolean, @RequestParam(defaultValue = "") newPassword: String): String {
        service.update(id, version, teamId, enabled, newPassword)
        return "redirect:/admin/team"
    }
}
