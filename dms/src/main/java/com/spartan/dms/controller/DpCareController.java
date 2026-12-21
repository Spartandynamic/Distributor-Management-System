package com.spartan.dms.controller;

import com.spartan.dms.dto.ApiResponse;
import com.spartan.dms.service.DpCareService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Account Manager page (account-manager.html). Account Manager + Admin mattum. */
@RestController
@RequestMapping("/api/v1/dp-care")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('ADMIN','ACCOUNT_MANAGER')")
public class DpCareController {

    private final DpCareService service;

    @GetMapping("/distributors")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.success("DP List", service.list());
    }

    @GetMapping("/distributors/{id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable Long id) {
        return ApiResponse.success("DP Details", service.detail(id));
    }

    @GetMapping("/report")
    public ApiResponse<List<Map<String, Object>>> report(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                         @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ApiResponse.success("Call Report", service.report(from, to));
    }

    @PostMapping("/calls")
    public ApiResponse<Map<String, Object>> add(@RequestBody DpCareService.CallIn body) {
        return ApiResponse.success("Call saved", service.addCall(body));
    }

    @PostMapping("/issues/{id}/resolve")
    public ApiResponse<Map<String, Object>> resolve(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return ApiResponse.success("Issue closed", service.resolve(id, body.get("note")));
    }
}
