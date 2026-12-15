package com.finledger.system.controller;

import com.finledger.system.dto.SystemInfoResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/system")
public class SystemController {

    private final SystemInfoResponse info;

    public SystemController(@Value("${finledger.version}") String version,
                            @Value("${finledger.environment}") String environment) {
        info = new SystemInfoResponse("FinLedger", version, "RUNNING", environment);
    }

    @GetMapping("/info")
    public SystemInfoResponse getInfo() {
        return info;
    }
}
