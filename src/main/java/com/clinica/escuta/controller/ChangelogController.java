package com.clinica.escuta.controller;

import com.clinica.escuta.DTO.ChangelogReleaseDTO;
import com.clinica.escuta.DTO.ChangelogReleaseDTO.ChangelogItemDTO;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@CrossOrigin(origins = "*")
@RestController
@RequestMapping("/changelog")
public class ChangelogController {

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

        // Non-admins ALWAYS receive only LOCADOR changelog entries
        if (!callerIsAdmin) {
            return ResponseEntity.ok(buildLocadorReleases());
        }

        if ("LOCADOR".equalsIgnoreCase(audience)) {
            return ResponseEntity.ok(buildLocadorReleases());
        }

        return ResponseEntity.ok(buildAdminReleases());
    }

    private List<ChangelogReleaseDTO> buildAdminReleases() {
        return List.of(
                ChangelogReleaseDTO.builder()
                        .version("1.3.0")
                        .releaseDate("28/11/2026")
                        .title("Transferência Parcial de Turnos, Changelog e Tour Completo")
                        .audience("ADMIN")
                        .items(List.of(
                                ChangelogItemDTO.builder()
                                        .category("feature")
                                        .categoryLabel("Novo Recurso")
                                        .title("Transferência de Horários de Turno para Outro Profissional")
                                        .description("Administradores agora podem selecionar uma ou mais horas específicas dentro de um Turno ou reserva multi-horário e transferi-las para outro profissional sem perder o restante do turno.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("feature")
                                        .categoryLabel("Novo Recurso")
                                        .title("Changelog Separado por Perfil (Admin e Locatário)")
                                        .description("Painel de novidades e notas de versão filtrado automaticamente pelo nível de acesso, mantendo correções administrativas visíveis apenas para a gestão.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("improvement")
                                        .categoryLabel("Melhoria")
                                        .title("Tour de Primeiro Acesso Atualizado (12 Módulos)")
                                        .description("O tour guiado para novos administradores agora cobre Feriados e Bloqueios, Fale Conosco e Histórico de Auditoria.")
                                        .build()
                        ))
                        .build(),
                ChangelogReleaseDTO.builder()
                        .version("1.2.0")
                        .releaseDate("17/11/2026")
                        .title("Alertas de Expiração, Cancelamento em Lote e Alta Performance")
                        .audience("ADMIN")
                        .items(List.of(
                                ChangelogItemDTO.builder()
                                        .category("feature")
                                        .categoryLabel("Novo Recurso")
                                        .title("Painel de Reservas Recorrentes Próximas da Expiração")
                                        .description("Acompanhamento no Dashboard de todos os locatários com Hora Fixa (mensal) ou Turno (anual) próximos do vencimento, com botão de lembrete via WhatsApp e renovação direta.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("feature")
                                        .categoryLabel("Novo Recurso")
                                        .title("Cancelamento em Massa e Busca de Profissional por Nome")
                                        .description("Seleção múltipla para cancelar várias reservas de uma só vez em Todas as Reservas e Aprovações, além de campo de pesquisa por nome no seletor de profissional.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("improvement")
                                        .categoryLabel("Melhoria")
                                        .title("Gestão do Canal Fale Conosco com Parecer Obrigatório")
                                        .description("Reformulação da antiga Ouvidoria para Fale Conosco, com registro obrigatório de parecer de solução, filtros server-side e retorno via WhatsApp.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("fix")
                                        .categoryLabel("Performance")
                                        .title("Otimização de Consultas SQL (Sem Tráfego Redundante de Imagens)")
                                        .description("As listagens de reservas, salas e profissionais agora utilizam projeções leves no banco de dados, reduzindo drasticamente o tempo de carregamento.")
                                        .build()
                        ))
                        .build()
        );
    }

    private List<ChangelogReleaseDTO> buildLocadorReleases() {
        return List.of(
                ChangelogReleaseDTO.builder()
                        .version("1.3.0")
                        .releaseDate("28/11/2026")
                        .title("Central de Novidades e Tour Guiado Atualizado")
                        .audience("LOCADOR")
                        .items(List.of(
                                ChangelogItemDTO.builder()
                                        .category("feature")
                                        .categoryLabel("Novo Recurso")
                                        .title("Painel de Novidades da Plataforma")
                                        .description("Acompanhe a qualquer momento as novas funcionalidades e melhorias liberadas para facilitar seus agendamentos na Clínica Escuta.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("improvement")
                                        .categoryLabel("Melhoria")
                                        .title("Tour de Primeiro Acesso Atualizado")
                                        .description("O guia interativo de boas-vindas foi atualizado com instruções sobre o canal Fale Conosco e os novos atalhos de gestão das suas reservas.")
                                        .build()
                        ))
                        .build(),
                ChangelogReleaseDTO.builder()
                        .version("1.2.0")
                        .releaseDate("17/11/2026")
                        .title("Alerta de Renovação, Cancelamento em Lote e Novo Fale Conosco")
                        .audience("LOCADOR")
                        .items(List.of(
                                ChangelogItemDTO.builder()
                                        .category("feature")
                                        .categoryLabel("Novo Recurso")
                                        .title("Alerta e Renovação Rápida de Hora Fixa e Turno")
                                        .description("Receba um aviso automático quando sua reserva de Hora Fixa (mensal) ou Turno (anual) estiver na última semana do ciclo e renove em 1 clique com sala, horário e próxima data já preenchidos.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("feature")
                                        .categoryLabel("Novo Recurso")
                                        .title("Cancelamento de Múltiplas Reservas de Uma Só Vez")
                                        .description("Em Minhas Reservas, selecione várias reservas simultaneamente para cancelar ou solicitar cancelamento em lote.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("improvement")
                                        .categoryLabel("Melhoria")
                                        .title("Novo Canal Fale Conosco com Retorno da Administração")
                                        .description("Compartilhe elogios, sugestões, comentários ou reclamações de forma identificada ou anônima, acompanhando a resposta da administração nas mensagens identificadas.")
                                        .build(),
                                ChangelogItemDTO.builder()
                                        .category("improvement")
                                        .categoryLabel("Melhoria")
                                        .title("Consulta de Disponibilidade Focada por Unidade")
                                        .description("Escolha a unidade ao acessar a agenda para visualizar as salas e horários disponíveis com carregamento muito mais rápido.")
                                        .build()
                        ))
                        .build()
        );
    }
}
