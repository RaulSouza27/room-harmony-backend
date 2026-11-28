package com.clinica.escuta.controller;

import com.clinica.escuta.DTO.ChangelogReleaseDTO;
import com.clinica.escuta.DTO.ChangelogReleaseDTO.ChangelogItemDTO;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

@CrossOrigin(origins = "*")
@RestController
@RequestMapping("/changelog")
public class ChangelogController {

    private static class ParsedRelease {
        String version;
        List<String> adminLines = new ArrayList<>();
        List<String> locadorLines = new ArrayList<>();
    }

    private static boolean isAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "admin".equals(a.getAuthority()));
    }

    @GetMapping
    public ResponseEntity<List<ChangelogReleaseDTO>> getChangelog(
            @RequestParam(required = false) String audience
    ) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean callerIsAdmin = isAdmin(auth);

        String targetAudience = (!callerIsAdmin || "LOCADOR".equalsIgnoreCase(audience))
                ? "LOCADOR"
                : "ADMIN";

        List<ParsedRelease> parsedReleases = parseChangelogFile();
        List<ChangelogReleaseDTO> response = new ArrayList<>();

        for (ParsedRelease pr : parsedReleases) {
            List<String> lines = "ADMIN".equals(targetAudience) ? pr.adminLines : pr.locadorLines;
            if (lines.isEmpty()) {
                continue;
            }

            List<ChangelogItemDTO> items = new ArrayList<>();
            for (String line : lines) {
                items.add(ChangelogItemDTO.builder()
                        .category("feature")
                        .categoryLabel("Atualização")
                        .title(line)
                        .description(line)
                        .build());
            }

            String cleanVersion = pr.version.replaceFirst("^[vV]", "");
            response.add(ChangelogReleaseDTO.builder()
                    .version(cleanVersion)
                    .releaseDate("")
                    .title("Versão v" + cleanVersion)
                    .audience(targetAudience)
                    .items(items)
                    .build());
        }

        return ResponseEntity.ok(response);
    }

    public String getLatestVersionFromChangelog(String fallbackVersion) {
        List<ParsedRelease> parsed = parseChangelogFile();
        if (!parsed.isEmpty() && parsed.get(0).version != null && !parsed.get(0).version.isBlank()) {
            return parsed.get(0).version;
        }
        return fallbackVersion;
    }

    private List<ParsedRelease> parseChangelogFile() {
        List<String> rawLines = readChangelogLines();
        List<ParsedRelease> releases = new ArrayList<>();
        ParsedRelease currentRelease = null;
        String currentSection = null; // "ADMIN" | "LOCADOR"

        for (String rawLine : rawLines) {
            if (rawLine == null) continue;
            String line = rawLine.trim();
            if (line.isEmpty()) continue;

            String lower = line.toLowerCase();
            if (lower.startsWith("versão:") || lower.startsWith("versao:")) {
                String ver = line.substring(line.indexOf(':') + 1).trim();
                currentRelease = new ParsedRelease();
                currentRelease.version = ver.isEmpty() ? "v1.0.0" : ver;
                releases.add(currentRelease);
                currentSection = null;
                continue;
            }

            if (lower.startsWith("admins:") || lower.startsWith("admin:") || lower.startsWith("administradores:")) {
                if (currentRelease == null) {
                    currentRelease = new ParsedRelease();
                    currentRelease.version = "v1.0.0";
                    releases.add(currentRelease);
                }
                currentSection = "ADMIN";
                continue;
            }

            if (lower.startsWith("locatários:") || lower.startsWith("locatarios:") || lower.startsWith("locatário:") || lower.startsWith("locatario:")) {
                if (currentRelease == null) {
                    currentRelease = new ParsedRelease();
                    currentRelease.version = "v1.0.0";
                    releases.add(currentRelease);
                }
                currentSection = "LOCADOR";
                continue;
            }

            if (line.startsWith("-") || line.startsWith("*")) {
                String itemText = line.substring(1).trim();
                if (!itemText.isEmpty() && currentRelease != null && currentSection != null) {
                    if ("ADMIN".equals(currentSection)) {
                        currentRelease.adminLines.add(itemText);
                    } else if ("LOCADOR".equals(currentSection)) {
                        currentRelease.locadorLines.add(itemText);
                    }
                }
            }
        }

        return releases;
    }

    private List<String> readChangelogLines() {
        // 1. Tenta ler CHANGELOG.md da raiz do projeto backend (permite editar sem recompilar recursos)
        Path rootPath = Paths.get("CHANGELOG.md");
        if (Files.exists(rootPath)) {
            try {
                return Files.readAllLines(rootPath, StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
        }

        // 2. Fallback: lê CHANGELOG.md empacotado no classpath (src/main/resources/CHANGELOG.md)
        try {
            ClassPathResource resource = new ClassPathResource("CHANGELOG.md");
            if (resource.exists()) {
                try (InputStream is = resource.getInputStream();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    List<String> lines = new ArrayList<>();
                    String l;
                    while ((l = reader.readLine()) != null) {
                        lines.add(l);
                    }
                    return lines;
                }
            }
        } catch (Exception ignored) {
        }

        return List.of();
    }
}
