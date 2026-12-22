package com.tomato.common;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final InvariantService invariantService;

    public AdminController(InvariantService invariantService) {
        this.invariantService = invariantService;
    }

    @GetMapping("/invariants")
    public InvariantService.InvariantReport invariants() {
        return invariantService.checkAll();
    }
}
