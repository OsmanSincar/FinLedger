package com.finledger.system.dto;

public record SystemInfoResponse(
                String name,
                String version,
                String status,
                String environment) {
}