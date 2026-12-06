package com.clinica.escuta.controller;

import com.clinica.escuta.annotation.Auditable;
import com.clinica.escuta.DTO.ExpiringReservationAlertDTO;
import com.clinica.escuta.DTO.ReservationDTO;
import com.clinica.escuta.DTO.TransferReservationHoursRequestDTO;
import com.clinica.escuta.model.Reservation;
import com.clinica.escuta.model.Room;
import com.clinica.escuta.model.User;
import com.clinica.escuta.repository.ReservationRepository;
import com.clinica.escuta.repository.UserRepository;
import com.clinica.escuta.service.CreditService;
import com.clinica.escuta.service.TelegramNotificationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@CrossOrigin(origins = "*")
@RestController
@RequestMapping("/reservations")
public class ReservationsController {

    private final ReservationRepository reservationRepository;
    private final com.clinica.escuta.repository.RoomRepository roomRepository;
    private final com.clinica.escuta.repository.UnitRepository unitRepository;
    private final com.clinica.escuta.repository.HolidayRepository holidayRepository;
    private final TelegramNotificationService telegramNotificationService;
    private final UserRepository userRepository;
    private final CreditService creditService;

    public ReservationsController(
            ReservationRepository reservationRepository,
            com.clinica.escuta.repository.RoomRepository roomRepository,
            com.clinica.escuta.repository.UnitRepository unitRepository,
            com.clinica.escuta.repository.HolidayRepository holidayRepository,
            TelegramNotificationService telegramNotificationService,
            UserRepository userRepository) {
        this(reservationRepository, roomRepository, unitRepository, holidayRepository, telegramNotificationService, userRepository, null);
    }

    @Autowired
    public ReservationsController(
            ReservationRepository reservationRepository,
            com.clinica.escuta.repository.RoomRepository roomRepository,
            com.clinica.escuta.repository.UnitRepository unitRepository,
            com.clinica.escuta.repository.HolidayRepository holidayRepository,
            TelegramNotificationService telegramNotificationService,
            UserRepository userRepository,
            CreditService creditService) {
        this.reservationRepository = reservationRepository;
        this.roomRepository = roomRepository;
        this.unitRepository = unitRepository;
        this.holidayRepository = holidayRepository;
        this.telegramNotificationService = telegramNotificationService;
        this.userRepository = userRepository;
        this.creditService = creditService;
    }

    private static boolean isAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "admin".equals(a.getAuthority()));
    }

    private Optional<User> getAuthenticatedUser(Authentication auth) {
        if (auth == null || auth.getName() == null) return Optional.empty();
        return userRepository.findByUsername(auth.getName());
    }

    /** Resolve o id do usuário autenticado a partir do username guardado no JWT. */
    private Integer getAuthenticatedUserId(Authentication auth) {
        if (auth == null || auth.getName() == null) return null;
        return userRepository.findIdByUsername(auth.getName()).orElse(null);
    }

    /** Adquire lock pessimista na sala (com fallback para findById em testes unitários). */
    private Optional<Room> lockRoomAndGet(Integer roomId) {
        if (roomId == null) return Optional.empty();
        Optional<Room> locked = roomRepository.findByIdForUpdate(roomId);
        if (locked.isPresent()) {
            return locked;
        }
        return roomRepository.findById(roomId);
    }

    private static boolean isWholeHours(LocalTime start, LocalTime end) {
        if (start == null || end == null || !end.isAfter(start)) return false;
        return start.getMinute() == 0 && start.getSecond() == 0
                && end.getMinute() == 0 && end.getSecond() == 0;
    }

    private static int calculateWholeHours(LocalTime start, LocalTime end) {
        return (int) Duration.between(start, end).toHours();
    }

    @Transactional
    @Auditable(action = "SOLICITACAO_RESERVA", targetType = "RESERVA")
    @PostMapping
    public ResponseEntity<?> createReservation(@RequestBody ReservationDTO request) {
        if (request.getRoomsId() == null || request.getUserId() == null || request.getData() == null ||
            request.getHoraInicio() == null || request.getHoraFim() == null) {
            return ResponseEntity.badRequest().body("Missing required reservation fields.");
        }

        if (!isWholeHours(request.getHoraInicio(), request.getHoraFim())) {
            return ResponseEntity.badRequest().body("Só é possível reservar em horas inteiras.");
        }

        // Check if creator is admin from SecurityContext
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isCreatorAdmin = isAdmin(auth);
        Optional<User> actorOpt = getAuthenticatedUser(auth);

        // Non-admins can only create reservations for themselves
        Integer authenticatedUserId = null;
        if (!isCreatorAdmin) {
            authenticatedUserId = actorOpt.map(User::getId).orElse(null);
            if (authenticatedUserId == null) {
                return ResponseEntity.status(403).body("Usuário autenticado não encontrado.");
            }
        }
        Integer ownerUserId = isCreatorAdmin ? request.getUserId() : authenticatedUserId;
        boolean useCredits = Boolean.TRUE.equals(request.getPaidWithCredits());

        // If the creator is not admin and NOT using credits, require depositImage (receipt)
        if (!isCreatorAdmin && !useCredits && (request.getDepositImage() == null || request.getDepositImage().trim().isEmpty() || "empty".equalsIgnoreCase(request.getDepositImage().trim()))) {
            return ResponseEntity.badRequest().body("O comprovante de pagamento é obrigatório.");
        }

        // Lock room row to serialize concurrent reservations on the same room
        Optional<Room> roomOpt = lockRoomAndGet(request.getRoomsId());

        // Validate clinic hours
        if (!isValidWorkingHours(request.getRoomsId(), request.getData(), request.getHoraInicio(), request.getHoraFim())) {
            return ResponseEntity.badRequest().body("A reserva está fora do horário de funcionamento da unidade.");
        }

        // Determine recurrence string (default to "unica")
        String recorrencia = request.getRecorrencia() != null ? request.getRecorrencia() : "unica";
        int hoursPerOccurrence = calculateWholeHours(request.getHoraInicio(), request.getHoraFim());

        // Validate duration (bypassed for Admins or Credit Reservations which allow any whole number of hours >= 1)
        if (!isCreatorAdmin && !useCredits) {
            if ("semanal_anual".equals(recorrencia) || "turno".equals(recorrencia)) {
                if (!request.getHoraInicio().plusHours(4).equals(request.getHoraFim())) {
                    return ResponseEntity.badRequest().body("Turnos devem ter a duração exata de 4 horas.");
                }
            } else {
                // "unica" or "semanal_mensal" / "avulsa_fixa"
                if (!request.getHoraInicio().plusHours(1).equals(request.getHoraFim())) {
                    return ResponseEntity.badRequest().body("Reservas avulsas devem ter a duração exata de 1 hora.");
                }
            }
        }

        if (useCredits && !"unica".equals(recorrencia)) {
            return ResponseEntity.badRequest().body("Reservas com crédito devem ser feitas na modalidade avulsa (única).");
        }

        LocalDate startDate = request.getData();
        LocalDate endDate;

        if ("semanal_mensal".equals(recorrencia) || "semanal".equals(recorrencia)) {
            endDate = startDate.with(java.time.temporal.TemporalAdjusters.lastDayOfMonth());
        } else if ("semanal_anual".equals(recorrencia) || "turno".equals(recorrencia)) {
            endDate = startDate.with(java.time.temporal.TemporalAdjusters.lastDayOfYear());
        } else {
            endDate = startDate;
        }

        // Dry-run / Pre-validation for conflicts on all target dates
        LocalDate current = startDate;
        while (!current.isAfter(endDate)) {
            if (current.getDayOfWeek() != java.time.DayOfWeek.SUNDAY) {
                if (hasConflict(request.getRoomsId(), current, request.getHoraInicio(), request.getHoraFim(), -1)) {
                    return ResponseEntity.badRequest().body("Existe um conflito de horário no dia " + current + " na sala selecionada.");
                }
            }
            if (endDate.equals(startDate)) {
                break;
            }
            current = current.plusWeeks(1);
        }

        Integer roomUnitId = roomOpt.map(Room::getUnitId).orElse(null);
        String roomName = roomOpt.map(Room::getName).orElse("Sala #" + request.getRoomsId());

        if (useCredits && creditService == null) {
            return ResponseEntity.badRequest().body("Serviço de créditos indisponível.");
        }

        // Persist all reservations
        List<Reservation> savedList = new ArrayList<>();
        try {
            current = startDate;
            while (!current.isAfter(endDate)) {
                if (current.getDayOfWeek() != java.time.DayOfWeek.SUNDAY) {
                    Reservation reservation = new Reservation();
                    reservation.setRoomsId(request.getRoomsId());
                    reservation.setUserId(ownerUserId);
                    reservation.setData(current);
                    reservation.setHoraInicio(request.getHoraInicio());
                    reservation.setHoraFim(request.getHoraFim());
                    if (useCredits) {
                        reservation.setDepositImage("credito_pacote");
                        reservation.setPaidWithCredits(true);
                        reservation.setCreditHoursUsed(hoursPerOccurrence);
                    } else {
                        reservation.setDepositImage(request.getDepositImage() != null && !request.getDepositImage().isEmpty() ? request.getDepositImage() : "empty");
                        reservation.setPaidWithCredits(false);
                        reservation.setCreditHoursUsed(0);
                    }
                    reservation.setDescription(request.getDescription());
                    
                    // SECURITY: status/approval are decided by the server, never trusted from the client.
                    String statusVal;
                    String motivoVal;
                    String aprovadoVal;
                    if (useCredits) {
                        statusVal = "aprovada";
                        motivoVal = "";
                        aprovadoVal = "credito_automatico";
                    } else if (isCreatorAdmin) {
                        statusVal = "aprovada";
                        motivoVal = request.getMotivoNegacao() != null ? request.getMotivoNegacao() : "";
                        aprovadoVal = request.getAprovadoPor() != null && !request.getAprovadoPor().isEmpty()
                                ? request.getAprovadoPor()
                                : (auth != null ? auth.getName() : "admin");
                    } else {
                        statusVal = "pendente";
                        motivoVal = "";
                        aprovadoVal = "";
                    }
                    
                    reservation.setComments(statusVal + "|" + motivoVal + "|" + aprovadoVal + "|" + recorrencia);
                    reservation.setStatus(!"cancelada".equals(statusVal) && !"negada".equals(statusVal));
                    
                    Reservation saved = reservationRepository.save(reservation);
                    savedList.add(saved);

                    if (useCredits) {
                        creditService.consumeCreditsForReservation(
                                saved,
                                roomUnitId,
                                roomName,
                                hoursPerOccurrence,
                                actorOpt.orElse(null)
                        );
                    }
                }
                if (endDate.equals(startDate)) {
                    break;
                }
                current = current.plusWeeks(1);
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            if (!savedList.isEmpty()) {
                reservationRepository.deleteAll(savedList);
            }
            return ResponseEntity.badRequest().body(e.getMessage());
        }

        // Return the first saved reservation
        if (savedList.isEmpty()) {
            return ResponseEntity.badRequest().body("Nenhuma reserva pôde ser gerada.");
        }

        ReservationDTO resultDTO = new ReservationDTO(savedList.get(0), true, roomUnitId);
        boolean isSpecial = "reserva_especial_admin".equalsIgnoreCase(request.getDepositImage());
        telegramNotificationService.notifyNewReservation(resultDTO, isSpecial);

        return ResponseEntity.ok(resultDTO);
    }

    @GetMapping("/pending-count")
    public ResponseEntity<java.util.Map<String, Long>> getPendingCount() {
        long count = reservationRepository.countPendingActionable();
        return ResponseEntity.ok(java.util.Collections.singletonMap("count", count));
    }

    @GetMapping("/readAll")
    public ResponseEntity<List<ReservationDTO>> readAll(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Integer userId,
            @RequestParam(required = false) Integer roomId,
            @RequestParam(required = false) Integer unitId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false, defaultValue = "false") boolean includeReceipt
    ) {
        List<Reservation> all;
        if (includeReceipt) {
            if (startDate != null && endDate != null) {
                all = reservationRepository.findByDataBetween(startDate, endDate);
            } else if (userId != null) {
                all = reservationRepository.findByUserId(userId);
            } else if (roomId != null) {
                all = reservationRepository.findByRoomsId(roomId);
            } else {
                all = reservationRepository.findAll();
            }
        } else {
            if (startDate != null && endDate != null) {
                all = reservationRepository.findByDataBetweenLightweight(startDate, endDate);
            } else if (userId != null) {
                all = reservationRepository.findByUserIdLightweight(userId);
            } else if (roomId != null) {
                all = reservationRepository.findByRoomsIdLightweight(roomId);
            } else {
                all = reservationRepository.findAllLightweight();
            }
        }

        // Preload roomId -> unitId map in a single lightweight query (without Base64 room photos)
        java.util.Map<Integer, Integer> roomUnitMap = new java.util.HashMap<>();
        for (com.clinica.escuta.model.Room room : roomRepository.findAllLightweight()) {
            roomUnitMap.put(room.getId(), room.getUnitId());
        }

        List<ReservationDTO> list = new ArrayList<>();
        for (Reservation r : all) {
            Integer resUnitId = roomUnitMap.get(r.getRoomsId());

            if (unitId != null) {
                if (resUnitId == null || !resUnitId.equals(unitId)) {
                    continue;
                }
            }

            ReservationDTO dto = new ReservationDTO(r, includeReceipt, resUnitId);

            if (status != null && !status.trim().isEmpty()) {
                if (!status.equalsIgnoreCase(dto.getStatusString())) {
                    continue;
                }
            }

            if (roomId != null && !r.getRoomsId().equals(roomId)) {
                continue;
            }

            if (userId != null && !r.getUserId().equals(userId)) {
                continue;
            }

            list.add(dto);
        }
        return ResponseEntity.ok(list);
    }

    @GetMapping("/expiring-alerts")
    public ResponseEntity<List<ExpiringReservationAlertDTO>> getExpiringAlerts(
            @RequestParam(required = false) Integer userId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate referenceDate
    ) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isCallerAdmin = isAdmin(auth);

        Integer effectiveUserId = userId;
        if (!isCallerAdmin) {
            Integer authUserId = getAuthenticatedUserId(auth);
            if (authUserId == null) {
                return ResponseEntity.status(403).build();
            }
            effectiveUserId = authUserId;
        }

        LocalDate today = referenceDate != null ? referenceDate : LocalDate.now();

        List<Reservation> sourceReservations = effectiveUserId != null
                ? reservationRepository.findByUserIdLightweight(effectiveUserId)
                : reservationRepository.findByStatusTrueLightweight();

        // Preload rooms, units, and users in single lightweight queries (excluding Base64 photos)
        java.util.Map<Integer, com.clinica.escuta.model.Room> roomMap = new java.util.HashMap<>();
        for (com.clinica.escuta.model.Room room : roomRepository.findAllLightweight()) {
            roomMap.put(room.getId(), room);
        }

        java.util.Map<Integer, com.clinica.escuta.model.Unit> unitMap = new java.util.HashMap<>();
        for (com.clinica.escuta.model.Unit unit : unitRepository.findAll()) {
            unitMap.put(unit.getId(), unit);
        }

        java.util.Map<Integer, User> userMap = new java.util.HashMap<>();
        if (effectiveUserId != null) {
            userRepository.findByIdLightweight(effectiveUserId).ifPresent(u -> userMap.put(u.getId(), u));
        } else {
            for (User u : userRepository.findAllLightweight()) {
                userMap.put(u.getId(), u);
            }
        }

        // Track all active slot dates (userId_roomId_date_start_end) and group recurring series
        java.util.Set<String> activeSlotDates = new java.util.HashSet<>();
        java.util.Map<String, List<Reservation>> seriesGroups = new java.util.LinkedHashMap<>();

        for (Reservation r : sourceReservations) {
            if (!Boolean.TRUE.equals(r.getStatus())) {
                continue;
            }
            String statusStr = getStatusFromComments(r.getComments());
            if ("cancelada".equalsIgnoreCase(statusStr) || "negada".equalsIgnoreCase(statusStr)) {
                continue;
            }
            if (isSpecialAdminReservation(r)) {
                continue;
            }
            if (r.getData() == null || r.getHoraInicio() == null || r.getHoraFim() == null || r.getRoomsId() == null || r.getUserId() == null) {
                continue;
            }

            String startStr = formatTimeHHmm(r.getHoraInicio());
            String endStr = formatTimeHHmm(r.getHoraFim());
            activeSlotDates.add(r.getUserId() + "_" + r.getRoomsId() + "_" + r.getData() + "_" + startStr + "_" + endStr);

            String normalizedRec = normalizeRecorrencia(getRecorrenciaFromComments(r.getComments()));
            if (!"semanal_mensal".equals(normalizedRec) && !"semanal_anual".equals(normalizedRec)) {
                continue;
            }

            int dayOfWeek = r.getData().getDayOfWeek().getValue();
            String seriesKey = r.getUserId() + "_" + r.getRoomsId() + "_" + dayOfWeek + "_" + startStr + "_" + endStr + "_" + normalizedRec;
            seriesGroups.computeIfAbsent(seriesKey, k -> new ArrayList<>()).add(r);
        }

        java.time.format.DateTimeFormatter brDateFormatter = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        List<ExpiringReservationAlertDTO> alerts = new ArrayList<>();

        for (java.util.Map.Entry<String, List<Reservation>> entry : seriesGroups.entrySet()) {
            String seriesKey = entry.getKey();
            List<Reservation> occurrences = entry.getValue();
            if (occurrences.isEmpty()) {
                continue;
            }

            occurrences.sort(java.util.Comparator.comparing(Reservation::getData));
            Reservation lastRes = occurrences.get(occurrences.size() - 1);
            LocalDate lastDate = lastRes.getData();
            LocalDate nextStartDate = lastDate.plusWeeks(1);

            String startStr = formatTimeHHmm(lastRes.getHoraInicio());
            String endStr = formatTimeHHmm(lastRes.getHoraFim());

            // Check if the user already has an active reservation on nextStartDate in the same room and time
            String nextSlotKey = lastRes.getUserId() + "_" + lastRes.getRoomsId() + "_" + nextStartDate + "_" + startStr + "_" + endStr;
            if (activeSlotDates.contains(nextSlotKey)) {
                continue;
            }

            String normalizedRec = normalizeRecorrencia(getRecorrenciaFromComments(lastRes.getComments()));
            long daysUntil = java.time.temporal.ChronoUnit.DAYS.between(today, lastDate);

            // Expiration alert window:
            // - Hora Fixa (semanal_mensal): from 7 days before lastDate up to 5 days after lastDate
            // - Turno (semanal_anual): from 30 days before lastDate up to 7 days after lastDate
            boolean inWindow;
            if ("semanal_mensal".equals(normalizedRec)) {
                inWindow = daysUntil >= -5 && daysUntil <= 7;
            } else {
                inWindow = daysUntil >= -7 && daysUntil <= 30;
            }

            if (!inWindow) {
                continue;
            }

            com.clinica.escuta.model.Room room = roomMap.get(lastRes.getRoomsId());
            if (room != null && !Boolean.TRUE.equals(room.getStatus())) {
                continue;
            }
            Integer unitId = room != null ? room.getUnitId() : null;
            com.clinica.escuta.model.Unit unit = unitId != null ? unitMap.get(unitId) : null;
            if (unit != null && !Boolean.TRUE.equals(unit.getStatus())) {
                continue;
            }
            User owner = userMap.get(lastRes.getUserId());
            if (owner != null && !Boolean.TRUE.equals(owner.getStatus())) {
                continue;
            }

            String roomName = room != null ? room.getName() : "Sala #" + lastRes.getRoomsId();
            String unitName = unit != null ? unit.getName() : (unitId != null ? "Unidade #" + unitId : "Unidade");
            String userName = owner != null ? owner.getUsername() : "Profissional #" + lastRes.getUserId();
            String userEmail = owner != null ? owner.getEmail() : "";
            String userPhone = owner != null && owner.getPhone() != null ? owner.getPhone() : "";

            String recorrenciaLabel = "semanal_anual".equals(normalizedRec) ? "Turno (4h)" : "Hora avulsa fixa";
            String dayOfWeekLabel = getDayOfWeekLabelPt(lastDate.getDayOfWeek());
            String lastDateFormatted = lastDate.format(brDateFormatter);
            String nextStartDateFormatted = nextStartDate.format(brDateFormatter);
            String nextCycleLabel = "semanal_anual".equals(normalizedRec)
                    ? String.valueOf(nextStartDate.getYear())
                    : getMonthNamePt(nextStartDate.getMonthValue()) + "/" + nextStartDate.getYear();

            String urgencyLevel = daysUntil <= 2 ? "critical" : "warning";

            String timingPhrase;
            if (daysUntil < 0) {
                timingPhrase = "encerrou em " + lastDateFormatted;
            } else if (daysUntil == 0) {
                timingPhrase = "encerra hoje (" + lastDateFormatted + ")";
            } else if (daysUntil == 1) {
                timingPhrase = "encerra amanhã (" + lastDateFormatted + ")";
            } else {
                timingPhrase = "encerra em " + lastDateFormatted + " (faltam " + daysUntil + " dias)";
            }

            String alertTitle = daysUntil <= 0
                    ? "Renovação urgente — " + recorrenciaLabel
                    : "Reserva próxima de expirar — " + recorrenciaLabel;

            String alertMessage = String.format(
                    "Sua reserva de %s na %s (%s) — %s, das %s às %s — %s. Renove a partir de %s (%s) para manter o horário reservado.",
                    recorrenciaLabel,
                    roomName,
                    unitName,
                    dayOfWeekLabel,
                    startStr,
                    endStr,
                    timingPhrase,
                    nextStartDateFormatted,
                    nextCycleLabel
            );

            String whatsappMessage = String.format(
                    "Olá %s! Tudo bem? Passando para lembrar que sua reserva de %s na Clínica Escuta (%s · %s, %s das %s às %s) %s. Acesse o sistema para solicitar a renovação de %s (a partir de %s) e garantir o seu horário!",
                    userName,
                    recorrenciaLabel,
                    roomName,
                    unitName,
                    dayOfWeekLabel,
                    startStr,
                    endStr,
                    timingPhrase,
                    nextCycleLabel,
                    nextStartDateFormatted
            );

            alerts.add(ExpiringReservationAlertDTO.builder()
                    .seriesKey(seriesKey)
                    .lastReservationId(lastRes.getId())
                    .userId(lastRes.getUserId())
                    .userName(userName)
                    .userEmail(userEmail)
                    .userPhone(userPhone)
                    .roomId(lastRes.getRoomsId())
                    .roomName(roomName)
                    .unitId(unitId)
                    .unitName(unitName)
                    .recorrencia(normalizedRec)
                    .recorrenciaLabel(recorrenciaLabel)
                    .dayOfWeekLabel(dayOfWeekLabel)
                    .horaInicio(startStr)
                    .horaFim(endStr)
                    .lastDate(lastDate)
                    .lastDateFormatted(lastDateFormatted)
                    .daysUntilExpiration(daysUntil)
                    .urgencyLevel(urgencyLevel)
                    .alertTitle(alertTitle)
                    .alertMessage(alertMessage)
                    .whatsappMessage(whatsappMessage)
                    .nextStartDate(nextStartDate)
                    .nextStartDateFormatted(nextStartDateFormatted)
                    .nextCycleLabel(nextCycleLabel)
                    .build());
        }

        alerts.sort(java.util.Comparator.comparingLong(ExpiringReservationAlertDTO::getDaysUntilExpiration));
        return ResponseEntity.ok(alerts);
    }

    @GetMapping("/{id}/receipt")
    public ResponseEntity<?> getReceipt(@PathVariable Integer id) {
        Optional<Reservation> reservationOpt = reservationRepository.findById(id);
        if (reservationOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Reservation r = reservationOpt.get();
        java.util.Map<String, String> result = new java.util.HashMap<>();
        result.put("id", String.valueOf(r.getId()));
        result.put("depositImage", r.getDepositImage() != null ? r.getDepositImage() : "empty");
        return ResponseEntity.ok(result);
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getById(@PathVariable Integer id) {
        return reservationRepository.findById(id)
                .map(r -> {
                    Integer uId = roomRepository.findById(r.getRoomsId()).map(com.clinica.escuta.model.Room::getUnitId).orElse(null);
                    return ResponseEntity.ok(new ReservationDTO(r, true, uId));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @Transactional
    @Auditable(action = "ALTERACAO_RESERVA", targetType = "RESERVA")
    @PutMapping("/{id}")
    public ResponseEntity<?> updateReservation(@PathVariable Integer id, @RequestBody ReservationDTO request) {
        Optional<Reservation> reservationOpt = reservationRepository.findById(id);
        if (reservationOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        Reservation r = reservationOpt.get();
        boolean isCreditReservation = Boolean.TRUE.equals(r.getPaidWithCredits());
        String currentStatus = getStatusFromComments(r.getComments());

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isUpdaterAdmin = isAdmin(auth);
        Optional<User> actorOpt = getAuthenticatedUser(auth);

        boolean isDateTimeOrRoomChanged = (request.getData() != null && !request.getData().equals(r.getData()))
                || (request.getHoraInicio() != null && !request.getHoraInicio().equals(r.getHoraInicio()))
                || (request.getHoraFim() != null && !request.getHoraFim().equals(r.getHoraFim()))
                || (request.getRoomsId() != null && !request.getRoomsId().equals(r.getRoomsId()));

        if (!isUpdaterAdmin) {
            // Non-admins may only touch their own reservations
            Integer authenticatedUserId = actorOpt.map(User::getId).orElse(null);
            if (authenticatedUserId == null || !authenticatedUserId.equals(r.getUserId())) {
                return ResponseEntity.status(403).body("Você não tem permissão para alterar esta reserva.");
            }
            // Non-admins may only request cancellation or cancel reservations
            String requestedStatus = request.getStatusString();
            if (requestedStatus != null
                    && !"solicitacao_cancelamento".equals(requestedStatus)
                    && !"cancelada".equals(requestedStatus)) {
                return ResponseEntity.status(403).body("Locatários não podem alterar o status da reserva para '" + requestedStatus + "'.");
            }

            // Regras específicas de Reserva com Crédito vs. Reserva Avulsa para Locatário
            if (isCreditReservation) {
                // Trava de 24h: Com menos de 24h de antecedência, o locatário não pode cancelar nem editar
                LocalDateTime reservationStart = r.getData().atTime(r.getHoraInicio());
                LocalDateTime now = LocalDateTime.now();
                if (now.plusHours(24).isAfter(reservationStart)) {
                    return ResponseEntity.badRequest().body("Reservas com menos de 24 horas de antecedência ficam travadas e não podem ser canceladas ou editadas pelo locatário.");
                }
            } else {
                // Reserva avulsa:
                // 1) Se já estiver aprovada, locatário NÃO pode cancelar diretamente nem editar (apenas solicitar cancelamento com >= 24h)
                if ("aprovada".equals(currentStatus)) {
                    if ("cancelada".equals(requestedStatus)) {
                        return ResponseEntity.badRequest().body("Locatários não podem cancelar reservas avulsas aprovadas diretamente. Solicite o cancelamento ao administrador.");
                    }
                    if (!"solicitacao_cancelamento".equals(requestedStatus)) {
                        return ResponseEntity.status(403).body("Reservas avulsas aprovadas só podem ser alteradas pelo administrador.");
                    }
                }
                // 2) Solicitação de cancelamento exige >= 24h
                if ("solicitacao_cancelamento".equals(requestedStatus)) {
                    LocalDateTime reservationStart = r.getData().atTime(r.getHoraInicio());
                    LocalDateTime now = LocalDateTime.now();
                    if (now.plusHours(24).isAfter(reservationStart)) {
                        return ResponseEntity.badRequest().body("Solicitações de cancelamento só podem ser feitas com no mínimo 24 horas de antecedência.");
                    }
                }
            }
        }

        LocalDate targetDate = request.getData() != null ? request.getData() : r.getData();
        LocalTime targetStart = request.getHoraInicio() != null ? request.getHoraInicio() : r.getHoraInicio();
        LocalTime targetEnd = request.getHoraFim() != null ? request.getHoraFim() : r.getHoraFim();
        
        String recorrencia = request.getRecorrencia();
        if (recorrencia == null) {
            recorrencia = getRecorrenciaFromComments(r.getComments());
        }

        Integer targetRoomId = request.getRoomsId() != null ? request.getRoomsId() : r.getRoomsId();
        Optional<Room> targetRoomOpt = lockRoomAndGet(targetRoomId);

        if (isDateTimeOrRoomChanged) {
            if (!isWholeHours(targetStart, targetEnd)) {
                return ResponseEntity.badRequest().body("Só é possível reservar em horas inteiras.");
            }

            // Validate clinic hours
            if (!isValidWorkingHours(targetRoomId, targetDate, targetStart, targetEnd)) {
                return ResponseEntity.badRequest().body("A reserva está fora do horário de funcionamento da unidade.");
            }

            // Validate duration for non-admin on non-credit reservations
            if (!isUpdaterAdmin && !isCreditReservation) {
                if ("semanal_anual".equals(recorrencia) || "turno".equals(recorrencia)) {
                    if (!targetStart.plusHours(4).equals(targetEnd)) {
                        return ResponseEntity.badRequest().body("Turnos devem ter a duração exata de 4 horas.");
                    }
                } else {
                    if (!targetStart.plusHours(1).equals(targetEnd)) {
                        return ResponseEntity.badRequest().body("Reservas avulsas devem ter a duração exata de 1 hora.");
                    }
                }
            }

            // Check conflict
            if (hasConflict(targetRoomId, targetDate, targetStart, targetEnd, id)) {
                return ResponseEntity.badRequest().body("Existe um conflito de horário no dia " + targetDate + " na sala selecionada.");
            }
        }

        String statusVal = request.getStatusString() != null ? request.getStatusString() : currentStatus;
        String motivoVal;
        String aprovadoVal;
        if (isUpdaterAdmin) {
            motivoVal = request.getMotivoNegacao() != null ? request.getMotivoNegacao() : getMotivoFromComments(r.getComments());
            aprovadoVal = request.getAprovadoPor() != null ? request.getAprovadoPor() : getAprovadoFromComments(r.getComments());
        } else {
            // Non-admins cannot forge approval data
            motivoVal = getMotivoFromComments(r.getComments());
            aprovadoVal = getAprovadoFromComments(r.getComments());
            if (isDateTimeOrRoomChanged && request.getStatusString() == null) {
                if (isCreditReservation) {
                    // Reserva com crédito editada pelo locatário continua aprovada sem aprovação do admin
                    statusVal = "aprovada";
                    aprovadoVal = "credito_automatico";
                } else {
                    // Reserva avulsa reagendada pelo locatário requer nova aprovação do admin
                    statusVal = "pendente";
                    aprovadoVal = "";
                }
            }
        }

        // Tratamento contábil de créditos na edição ou no cancelamento
        if (isCreditReservation && creditService != null) {
            boolean isBeingCancelled = "cancelada".equalsIgnoreCase(statusVal) && !"cancelada".equalsIgnoreCase(currentStatus);
            if (isBeingCancelled) {
                creditService.refundCreditsForReservation(r, actorOpt.orElse(null), null);
            } else if (isDateTimeOrRoomChanged && !"cancelada".equalsIgnoreCase(statusVal)) {
                int newHours = calculateWholeHours(targetStart, targetEnd);
                Integer targetUnitId = targetRoomOpt.map(Room::getUnitId).orElse(null);
                String targetRoomName = targetRoomOpt.map(Room::getName).orElse("Sala #" + targetRoomId);
                try {
                    creditService.validateAndAdjustReservationEdit(
                            r,
                            targetUnitId,
                            targetRoomName,
                            targetDate,
                            targetStart,
                            targetEnd,
                            newHours,
                            actorOpt.orElse(null)
                    );
                    r.setCreditHoursUsed(newHours);
                } catch (IllegalArgumentException | IllegalStateException e) {
                    return ResponseEntity.badRequest().body(e.getMessage());
                }
            }
        }

        if (request.getRoomsId() != null) r.setRoomsId(request.getRoomsId());
        if (isUpdaterAdmin && request.getUserId() != null) r.setUserId(request.getUserId());
        if (request.getData() != null) r.setData(request.getData());
        if (request.getHoraInicio() != null) r.setHoraInicio(request.getHoraInicio());
        if (request.getHoraFim() != null) r.setHoraFim(request.getHoraFim());
        if (!isCreditReservation && request.getDepositImage() != null) r.setDepositImage(request.getDepositImage());
        if (request.getDescription() != null) r.setDescription(request.getDescription());
        
        r.setComments(statusVal + "|" + motivoVal + "|" + aprovadoVal + "|" + recorrencia);
        r.setStatus(!"cancelada".equals(statusVal) && !"negada".equals(statusVal));

        Reservation saved = reservationRepository.save(r);
        Integer savedUnitId = targetRoomOpt.map(Room::getUnitId).orElse(null);
        return ResponseEntity.ok(new ReservationDTO(saved, true, savedUnitId));
    }

    @Transactional
    @Auditable(action = "EXCLUSAO_RESERVA", targetType = "RESERVA")
    @PreAuthorize("hasAuthority('admin')")
    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteReservation(@PathVariable Integer id) {
        Optional<Reservation> resOpt = reservationRepository.findById(id);
        if (resOpt.isEmpty() && !reservationRepository.existsById(id)) {
            return ResponseEntity.notFound().build();
        }
        if (resOpt.isPresent()) {
            Reservation r = resOpt.get();
            String currentStatus = getStatusFromComments(r.getComments());
            if (Boolean.TRUE.equals(r.getPaidWithCredits()) && !"cancelada".equalsIgnoreCase(currentStatus) && creditService != null) {
                Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                creditService.refundCreditsForReservation(r, getAuthenticatedUser(auth).orElse(null), "Estorno por exclusão administrativa da reserva #" + r.getId());
            }
        }
        reservationRepository.deleteById(id);
        return ResponseEntity.ok("Reservation deleted successfully.");
    }

    @Transactional
    @Auditable(action = "EXCLUSAO_LOTE_RESERVA", targetType = "RESERVA")
    @PreAuthorize("hasAuthority('admin')")
    @PostMapping("/delete-batch")
    public ResponseEntity<?> deleteReservationsBatch(@RequestBody List<Integer> ids) {
        if (ids == null || ids.isEmpty()) {
            return ResponseEntity.badRequest().body("No IDs provided.");
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        User actor = getAuthenticatedUser(auth).orElse(null);
        for (Integer id : ids) {
            Optional<Reservation> resOpt = reservationRepository.findById(id);
            if (resOpt.isPresent()) {
                Reservation r = resOpt.get();
                String currentStatus = getStatusFromComments(r.getComments());
                if (Boolean.TRUE.equals(r.getPaidWithCredits()) && !"cancelada".equalsIgnoreCase(currentStatus) && creditService != null) {
                    creditService.refundCreditsForReservation(r, actor, "Estorno por exclusão em lote da reserva #" + r.getId());
                }
                reservationRepository.deleteById(id);
            } else if (reservationRepository.existsById(id)) {
                reservationRepository.deleteById(id);
            }
        }
        return ResponseEntity.ok("Reservations deleted successfully.");
    }

    @Transactional
    @Auditable(action = "CANCELAMENTO_LOTE_RESERVA", targetType = "RESERVA")
    @PostMapping("/cancel-batch")
    public ResponseEntity<?> cancelReservationsBatch(@RequestBody List<Integer> ids) {
        if (ids == null || ids.isEmpty()) {
            return ResponseEntity.badRequest().body("Nenhuma reserva selecionada.");
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isCallerAdmin = isAdmin(auth);
        User actor = getAuthenticatedUser(auth).orElse(null);
        Integer authenticatedUserId = null;
        if (!isCallerAdmin) {
            authenticatedUserId = actor != null ? actor.getId() : getAuthenticatedUserId(auth);
            if (authenticatedUserId == null) {
                return ResponseEntity.status(403).body("Usuário autenticado não encontrado.");
            }
        }

        List<Reservation> reservations = reservationRepository.findAllById(ids);
        List<Reservation> toUpdate = new ArrayList<>();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();

        for (Reservation r : reservations) {
            if (!isCallerAdmin && !authenticatedUserId.equals(r.getUserId())) {
                return ResponseEntity.status(403).body("Você não tem permissão para cancelar reservas de outro profissional.");
            }

            String currentStatus = getStatusFromComments(r.getComments());
            if ("cancelada".equalsIgnoreCase(currentStatus) || "negada".equalsIgnoreCase(currentStatus)) {
                continue;
            }

            String motivoVal = getMotivoFromComments(r.getComments());
            String aprovadoVal = getAprovadoFromComments(r.getComments());
            String recorrencia = getRecorrenciaFromComments(r.getComments());
            boolean isCreditReservation = Boolean.TRUE.equals(r.getPaidWithCredits());

            if (isCallerAdmin) {
                if (isCreditReservation && creditService != null) {
                    creditService.refundCreditsForReservation(
                            r,
                            actor,
                            "Estorno por cancelamento em lote da reserva #" + r.getId()
                    );
                }
                r.setComments("cancelada|" + motivoVal + "|" + aprovadoVal + "|" + recorrencia);
                r.setStatus(false);
                toUpdate.add(r);
            } else {
                if ("aprovada".equalsIgnoreCase(currentStatus)) {
                    if (r.getData() != null && r.getHoraInicio() != null) {
                        java.time.LocalDateTime reservationStart = r.getData().atTime(r.getHoraInicio());
                        if (now.plusHours(24).isAfter(reservationStart)) {
                            continue;
                        }
                    }
                    if (isCreditReservation) {
                        if (creditService != null) {
                            creditService.refundCreditsForReservation(
                                    r,
                                    actor,
                                    "Estorno por cancelamento em lote da reserva #" + r.getId()
                            );
                        }
                        r.setComments("cancelada|" + motivoVal + "|" + aprovadoVal + "|" + recorrencia);
                        r.setStatus(false);
                    } else {
                        r.setComments("solicitacao_cancelamento|" + motivoVal + "|" + aprovadoVal + "|" + recorrencia);
                        r.setStatus(true);
                    }
                    toUpdate.add(r);
                } else if ("pendente".equalsIgnoreCase(currentStatus) || "reagendar".equalsIgnoreCase(currentStatus)) {
                    if (isCreditReservation && creditService != null) {
                        creditService.refundCreditsForReservation(
                                r,
                                actor,
                                "Estorno por cancelamento em lote da reserva #" + r.getId()
                        );
                    }
                    r.setComments("cancelada|" + motivoVal + "|" + aprovadoVal + "|" + recorrencia);
                    r.setStatus(false);
                    toUpdate.add(r);
                }
            }
        }

        if (!toUpdate.isEmpty()) {
            reservationRepository.saveAll(toUpdate);
        }
        return ResponseEntity.ok("Reservations cancelled successfully.");
    }

    @Auditable(action = "TRANSFERENCIA_HORARIO_TURNO", targetType = "RESERVA")
    @PreAuthorize("hasAuthority('admin')")
    @PostMapping("/{id}/transfer-hours")
    public ResponseEntity<?> transferReservationHours(
            @PathVariable Integer id,
            @RequestBody TransferReservationHoursRequestDTO request
    ) {
        if (request == null || request.getTargetUserId() == null || request.getSlots() == null || request.getSlots().isEmpty()) {
            return ResponseEntity.badRequest().body("Informe o profissional destinatário e ao menos um horário para transferir.");
        }

        Optional<Reservation> originalOpt = reservationRepository.findById(id);
        if (originalOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        Reservation original = originalOpt.get();
        String originalStatus = getStatusFromComments(original.getComments());
        if (!Boolean.TRUE.equals(original.getStatus()) || "cancelada".equalsIgnoreCase(originalStatus) || "negada".equalsIgnoreCase(originalStatus)) {
            return ResponseEntity.badRequest().body("Não é possível transferir horários de uma reserva cancelada ou negada.");
        }

        if (original.getUserId().equals(request.getTargetUserId())) {
            return ResponseEntity.badRequest().body("Selecione um profissional diferente do titular atual da reserva.");
        }

        Optional<User> targetUserOpt = userRepository.findByIdLightweight(request.getTargetUserId());
        if (targetUserOpt.isEmpty() || !Boolean.TRUE.equals(targetUserOpt.get().getStatus())) {
            return ResponseEntity.badRequest().body("Profissional destinatário não encontrado ou inativo.");
        }

        LocalTime origStart = original.getHoraInicio();
        LocalTime origEnd = original.getHoraFim();
        if (origStart == null || origEnd == null || !origStart.isBefore(origEnd)) {
            return ResponseEntity.badRequest().body("Horário da reserva original é inválido.");
        }

        // Collect all valid 1-hour slots in [origStart, origEnd)
        List<LocalTime> allSlots = new ArrayList<>();
        LocalTime cursor = origStart;
        while (!cursor.plusHours(1).isAfter(origEnd)) {
            allSlots.add(cursor);
            cursor = cursor.plusHours(1);
        }

        if (allSlots.isEmpty()) {
            return ResponseEntity.badRequest().body("A reserva não possui blocos de 1 hora válidos para transferência.");
        }

        java.util.Set<LocalTime> selectedSlots = new java.util.HashSet<>();
        for (String slotStr : request.getSlots()) {
            if (slotStr == null || slotStr.isBlank()) continue;
            String normalized = slotStr.trim().length() == 5 ? slotStr.trim() + ":00" : slotStr.trim();
            try {
                LocalTime parsed = LocalTime.parse(normalized);
                if (!allSlots.contains(parsed)) {
                    return ResponseEntity.badRequest().body("O horário " + slotStr + " não pertence ao intervalo desta reserva.");
                }
                selectedSlots.add(parsed);
            } catch (Exception e) {
                return ResponseEntity.badRequest().body("Formato de horário inválido: " + slotStr);
            }
        }

        if (selectedSlots.isEmpty()) {
            return ResponseEntity.badRequest().body("Selecione ao menos um horário válido para transferir.");
        }

        // Group contiguous 1-hour slots by whether they are transferred or kept by the original owner
        record HourSegment(LocalTime start, LocalTime end, boolean transferred) {}
        List<HourSegment> segments = new ArrayList<>();
        for (LocalTime slotStart : allSlots) {
            boolean isTransferred = selectedSlots.contains(slotStart);
            LocalTime slotEnd = slotStart.plusHours(1);
            if (!segments.isEmpty()) {
                HourSegment last = segments.get(segments.size() - 1);
                if (last.transferred() == isTransferred && last.end().equals(slotStart)) {
                    segments.set(segments.size() - 1, new HourSegment(last.start(), slotEnd, isTransferred));
                    continue;
                }
            }
            segments.add(new HourSegment(slotStart, slotEnd, isTransferred));
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String adminActor = auth != null && auth.getName() != null ? auth.getName() : "admin";
        Integer originalOwnerId = original.getUserId();
        String originalOwnerName = userRepository.findByIdLightweight(originalOwnerId)
                .map(User::getUsername)
                .orElse("Admin #" + originalOwnerId);

        Integer originalRoomId = original.getRoomsId();
        LocalDate originalDate = original.getData();
        String originalDeposit = original.getDepositImage() != null && !original.getDepositImage().isEmpty()
                ? original.getDepositImage()
                : "empty";
        String originalDesc = original.getDescription();
        String originalComments = original.getComments();

        String transferNote = "[Horário cedido por " + originalOwnerName + "]";
        if (request.getObservacoes() != null && !request.getObservacoes().trim().isEmpty()) {
            transferNote += " " + request.getObservacoes().trim();
        }
        if (transferNote.length() > 250) {
            transferNote = transferNote.substring(0, 250);
        }
        String transferredComments = "aprovada||" + adminActor + "|unica";

        Reservation primaryTransferred = null;

        for (int i = 0; i < segments.size(); i++) {
            HourSegment seg = segments.get(i);
            Reservation entity = (i == 0) ? original : new Reservation();
            entity.setRoomsId(originalRoomId);
            entity.setData(originalDate);
            entity.setHoraInicio(seg.start());
            entity.setHoraFim(seg.end());
            entity.setStatus(true);

            if (seg.transferred()) {
                entity.setUserId(request.getTargetUserId());
                entity.setDepositImage("reserva_especial_admin".equalsIgnoreCase(originalDeposit) ? "empty" : originalDeposit);
                entity.setDescription(transferNote);
                entity.setComments(transferredComments);
                Reservation saved = reservationRepository.save(entity);
                if (primaryTransferred == null) {
                    primaryTransferred = saved;
                }
            } else {
                entity.setUserId(originalOwnerId);
                entity.setDepositImage(originalDeposit);
                entity.setDescription(originalDesc);
                entity.setComments(originalComments);
                reservationRepository.save(entity);
            }
        }

        Reservation referenceResult = primaryTransferred != null ? primaryTransferred : original;
        Integer unitId = roomRepository.findById(originalRoomId)
                .map(com.clinica.escuta.model.Room::getUnitId)
                .orElse(null);

        return ResponseEntity.ok(new ReservationDTO(referenceResult, false, unitId));
    }

    private boolean isValidWorkingHours(Integer roomId, LocalDate date, LocalTime start, LocalTime end) {
        if (start == null || end == null || start.isAfter(end) || start.equals(end) || roomId == null || date == null) {
            return false;
        }

        Optional<com.clinica.escuta.model.Room> roomOpt = roomRepository.findById(roomId);
        if (roomOpt.isEmpty()) {
            return false;
        }
        com.clinica.escuta.model.Room room = roomOpt.get();

        Optional<com.clinica.escuta.model.Unit> unitOpt = unitRepository.findById(room.getUnitId());
        if (unitOpt.isEmpty()) {
            return false;
        }
        com.clinica.escuta.model.Unit unit = unitOpt.get();

        // Check if date falls on an active holiday for this unit or global holiday
        List<com.clinica.escuta.model.Holiday> activeHolidays = holidayRepository.findByStatusTrue();
        for (com.clinica.escuta.model.Holiday h : activeHolidays) {
            if (!date.isBefore(h.getStartDate()) && !date.isAfter(h.getEndDate())) {
                if (h.getUnitId() == null || h.getUnitId().equals(unit.getId())) {
                    return false;
                }
            }
        }

        java.util.Map<String, ?> hours = unit.getBusinessHours();
        if (hours == null || hours.isEmpty()) {
            hours = com.clinica.escuta.DTO.UnitDTO.createDefaultBusinessHours();
        }

        int dayIndex = date.getDayOfWeek().getValue(); // Monday=1 ... Sunday=7
        if (dayIndex == 7) {
            dayIndex = 0; // 0 is Sunday in businessHours JSON
        }

        Object scheduleObj = hours.get(String.valueOf(dayIndex));
        com.clinica.escuta.DTO.DayScheduleDTO daySchedule = getDaySchedule(scheduleObj);
        if (daySchedule == null || !daySchedule.isAtivo() || daySchedule.getAbertura() == null || daySchedule.getFechamento() == null) {
            return false;
        }

        try {
            LocalTime abertura = LocalTime.parse(daySchedule.getAbertura().length() == 5 ? daySchedule.getAbertura() + ":00" : daySchedule.getAbertura());
            LocalTime fechamento = LocalTime.parse(daySchedule.getFechamento().length() == 5 ? daySchedule.getFechamento() + ":00" : daySchedule.getFechamento());
            return !start.isBefore(abertura) && !end.isAfter(fechamento);
        } catch (Exception e) {
            return false;
        }
    }

    private com.clinica.escuta.DTO.DayScheduleDTO getDaySchedule(Object scheduleObj) {
        if (scheduleObj == null) return null;
        if (scheduleObj instanceof com.clinica.escuta.DTO.DayScheduleDTO dto) {
            return dto;
        }
        if (scheduleObj instanceof java.util.Map<?, ?> map) {
            com.clinica.escuta.DTO.DayScheduleDTO dto = new com.clinica.escuta.DTO.DayScheduleDTO();
            Object ativo = map.get("ativo");
            if (ativo == null) ativo = map.get("active");
            if (ativo instanceof Boolean b) dto.setAtivo(b);
            else if (ativo instanceof String s) dto.setAtivo(Boolean.parseBoolean(s));

            Object abertura = map.get("abertura");
            if (abertura == null) abertura = map.get("opening");
            if (abertura != null) dto.setAbertura(String.valueOf(abertura));

            Object fechamento = map.get("fechamento");
            if (fechamento == null) fechamento = map.get("closing");
            if (fechamento != null) dto.setFechamento(String.valueOf(fechamento));

            return dto;
        }
        return null;
    }

    private boolean hasConflict(Integer roomId, LocalDate date, LocalTime start, LocalTime end, Integer ignoreId) {
        List<Reservation> activeReservations = reservationRepository.findByRoomsIdAndDataAndStatusTrue(roomId, date);
        for (Reservation r : activeReservations) {
            if (r.getId().equals(ignoreId)) {
                continue;
            }
            if (start.isBefore(r.getHoraFim()) && r.getHoraInicio().isBefore(end)) {
                return true;
            }
        }
        return false;
    }

    private String getStatusFromComments(String comments) {
        if (comments != null && comments.contains("|")) {
            String[] parts = comments.split("\\|", -1);
            if (parts.length > 0 && !parts[0].isEmpty()) return parts[0];
        }
        return "pendente";
    }

    private String getMotivoFromComments(String comments) {
        if (comments != null && comments.contains("|")) {
            String[] parts = comments.split("\\|", -1);
            if (parts.length > 1) return parts[1];
        }
        return "";
    }

    private String getAprovadoFromComments(String comments) {
        if (comments != null && comments.contains("|")) {
            String[] parts = comments.split("\\|", -1);
            if (parts.length > 2) return parts[2];
        }
        return "";
    }

    private String getRecorrenciaFromComments(String comments) {
        if (comments != null && comments.contains("|")) {
            String[] parts = comments.split("\\|", -1);
            if (parts.length > 3 && !parts[3].isEmpty()) {
                return parts[3];
            }
        }
        return "unica";
    }

    private boolean isSpecialAdminReservation(Reservation r) {
        if ("reserva_especial_admin".equalsIgnoreCase(r.getDepositImage())) {
            return true;
        }
        return r.getDescription() != null && r.getDescription().contains("[Reserva Especial Admin]");
    }

    private String formatTimeHHmm(LocalTime time) {
        if (time == null) return "";
        String str = time.toString();
        return str.length() >= 5 ? str.substring(0, 5) : str;
    }

    private String normalizeRecorrencia(String rec) {
        if ("semanal_mensal".equalsIgnoreCase(rec) || "semanal".equalsIgnoreCase(rec)) {
            return "semanal_mensal";
        }
        if ("semanal_anual".equalsIgnoreCase(rec) || "turno".equalsIgnoreCase(rec)) {
            return "semanal_anual";
        }
        return "unica";
    }

    private String getDayOfWeekLabelPt(java.time.DayOfWeek dayOfWeek) {
        return switch (dayOfWeek) {
            case MONDAY -> "Segunda-feira";
            case TUESDAY -> "Terça-feira";
            case WEDNESDAY -> "Quarta-feira";
            case THURSDAY -> "Quinta-feira";
            case FRIDAY -> "Sexta-feira";
            case SATURDAY -> "Sábado";
            case SUNDAY -> "Domingo";
        };
    }

    private String getMonthNamePt(int month) {
        return switch (month) {
            case 1 -> "Janeiro";
            case 2 -> "Fevereiro";
            case 3 -> "Março";
            case 4 -> "Abril";
            case 5 -> "Maio";
            case 6 -> "Junho";
            case 7 -> "Julho";
            case 8 -> "Agosto";
            case 9 -> "Setembro";
            case 10 -> "Outubro";
            case 11 -> "Novembro";
            case 12 -> "Dezembro";
            default -> String.valueOf(month);
        };
    }
}
