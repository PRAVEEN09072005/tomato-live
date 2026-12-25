package com.tomatolive.auth;

import com.tomatolive.common.CurrentUser;
import com.tomatolive.common.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** M1 — registration, login and current-actor endpoints. */
@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth", description = "Registration, login and JWT identity")
public class AuthController {

    private final AccountService accountService;

    public AuthController(AccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping("/register")
    @SecurityRequirements
    @Operation(summary = "Register a customer, restaurant or rider and receive a JWT")
    public ResponseEntity<ActorResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(accountService.register(request));
    }

    @PostMapping("/login")
    @SecurityRequirements
    @Operation(summary = "Log in with email and password and receive a JWT")
    public ActorResponse login(@Valid @RequestBody LoginRequest request) {
        return accountService.login(request);
    }

    @GetMapping("/me")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Return the authenticated actor with a fresh JWT")
    public ActorResponse me() {
        CurrentUser current = SecurityUtils.require();
        return accountService.me(current);
    }
}
