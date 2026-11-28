package com.clinica.escuta.DTO;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChangelogReleaseDTO {
    private String version;
    private String releaseDate;
    private String title;
    private String audience; // "ADMIN" | "LOCADOR"
    private List<ChangelogItemDTO> items;

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChangelogItemDTO {
        private String category; // "feature" | "improvement" | "fix"
        private String categoryLabel;
        private String title;
        private String description;
    }
}
