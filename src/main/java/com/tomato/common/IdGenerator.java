package com.tomato.common;

import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class IdGenerator {

    public UUID newId() {
        return UUID.randomUUID();
    }
}
