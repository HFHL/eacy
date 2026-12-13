package com.eacy.api.access;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AccessController {
    private final AccessService access;

    AccessController(AccessService access) {
        this.access = access;
    }

    @GetMapping(AccessSecurity.ME)
    AccessService.CurrentAccess me() {
        return access.current();
    }
}
