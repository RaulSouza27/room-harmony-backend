package com.clinica.escuta.DTO;

import com.clinica.escuta.model.Room;
import com.fasterxml.jackson.annotation.JsonAlias;
import lombok.Getter;
import lombok.Setter;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
public class RoomDTO {
    private Integer id;
    private String name;
    private Integer unitId;
    private boolean status;
    private String description;
    private String comments;
    @JsonAlias("pix_key")
    private String pixKey;
    private List<String> photos;
    private Integer photoCount;

    public RoomDTO() {
        this.photos = new ArrayList<>();
        this.photoCount = 0;
    }

    public RoomDTO(Room room) {
        this(room, true);
    }

    public RoomDTO(Room room, boolean includePhotos) {
        this.id = room.getId();
        this.name = room.getName();
        this.unitId = room.getUnitId();
        this.status = Boolean.TRUE.equals(room.getStatus());
        this.description = room.getDescription();
        this.comments = room.getComments();
        this.pixKey = room.getPixKey();
        
        int count = 0;
        if (room.getPhoto1() != null && !room.getPhoto1().isEmpty()) count++;
        if (room.getPhoto2() != null && !room.getPhoto2().isEmpty()) count++;
        if (room.getPhoto3() != null && !room.getPhoto3().isEmpty()) count++;
        if (room.getPhoto4() != null && !room.getPhoto4().isEmpty()) count++;
        this.photoCount = count;

        this.photos = new ArrayList<>();
        if (includePhotos) {
            if (room.getPhoto1() != null && !room.getPhoto1().isEmpty()) {
                this.photos.add(room.getPhoto1());
            }
            if (room.getPhoto2() != null && !room.getPhoto2().isEmpty()) {
                this.photos.add(room.getPhoto2());
            }
            if (room.getPhoto3() != null && !room.getPhoto3().isEmpty()) {
                this.photos.add(room.getPhoto3());
            }
            if (room.getPhoto4() != null && !room.getPhoto4().isEmpty()) {
                this.photos.add(room.getPhoto4());
            }
        }
    }
}
