package com.clinica.escuta.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

@CrossOrigin(origins = "*")
@RestController
@RequestMapping("/version")
public class VersionController {

    @Value("${app.version}")
    private String appVersion;

    private final ChangelogController changelogController;

    public VersionController() {
        this.changelogController = null;
    }

    @Autowired
    public VersionController(ChangelogController changelogController) {
        this.changelogController = changelogController;
    }

    @GetMapping
    public ResponseEntity<Map<String, String>> getVersion() {
        Map<String, String> response = new HashMap<>();
        String version = changelogController != null
                ? changelogController.getLatestVersionFromChangelog(appVersion)
                : appVersion;
        response.put("version", version);
        return ResponseEntity.ok(response);
    }
}
