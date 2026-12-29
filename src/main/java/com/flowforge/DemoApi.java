package com.flowforge;

import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/demo")
class DemoApi {
    private final DemoWorkspace demo;
    private final boolean publicOnly;
    DemoApi(DemoWorkspace demo, @Value("${flowforge.cloud-enabled:false}") boolean publicOnly) { this.demo = demo; this.publicOnly = publicOnly; }

    @GetMapping("/status")
    Map<String,Boolean> status() { return Map.of("enabled", demo.available(), "publicOnly", publicOnly); }

    @PostMapping("/actions/{action}")
    Map<String,Object> action(@PathVariable String action,
        @RequestHeader(value="X-API-Key", required=false) String marker,
        @RequestBody(required=false) String body) {
        if (body != null && !body.isBlank())
            throw new ApiException(HttpStatus.BAD_REQUEST, "Demo actions use fixed server-side input");
        return demo.run(marker, action);
    }
}
