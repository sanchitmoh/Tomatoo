package com.tomato.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.util.Map;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtAuthenticationFilter jwtFilter,
            ObjectProvider<RateLimitFilter> rateLimitFilter,
            ObjectMapper objectMapper,
            @Value("${tomato.eval.enabled:false}") boolean evalEnabled,
            @Value("${tomato.security.public-ops-endpoints:false}") boolean publicOpsEndpoints
    ) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> {
                            res.setStatus(ErrorCode.UNAUTHENTICATED.status().value());
                            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            objectMapper.writeValue(res.getOutputStream(),
                                    ErrorResponse.of(ErrorCode.UNAUTHENTICATED, "Authentication required", Map.of(), RequestIdFilter.current()));
                        })
                        .accessDeniedHandler((req, res, ex) -> {
                            res.setStatus(ErrorCode.FORBIDDEN.status().value());
                            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            objectMapper.writeValue(res.getOutputStream(),
                                    ErrorResponse.of(ErrorCode.FORBIDDEN, "Access denied", Map.of(), RequestIdFilter.current()));
                        }))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(
                            "/api/auth/**",
                            "/api/payments/webhook",
                            "/api/orders/*/track",
                            "/actuator/health",
                            "/actuator/health/**"
                    ).permitAll();
                    if (publicOpsEndpoints) {
                        auth.requestMatchers(
                                "/docs",
                                "/docs/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v3/api-docs/**",
                                "/actuator/prometheus"
                        ).permitAll();
                    } else {
                        auth.requestMatchers(
                                "/docs",
                                "/docs/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v3/api-docs/**",
                                "/actuator/prometheus"
                        ).hasRole("ADMIN");
                    }
                    if (evalEnabled) {
                        auth.requestMatchers("/api/eval/actors").permitAll();
                    }
                    auth.requestMatchers("/api/admin/**").hasRole("ADMIN");
                    auth.anyRequest().authenticated();
                })
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);

        rateLimitFilter.ifAvailable(rl -> http.addFilterAfter(rl, JwtAuthenticationFilter.class));

        return http.build();
    }
}
