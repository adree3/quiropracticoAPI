package com.example.quiropracticoapi.controller;

import com.example.quiropracticoapi.model.Cita;
import com.example.quiropracticoapi.repository.CitaRepository;
import com.example.quiropracticoapi.service.impl.WhatsAppCloudService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/webhooks/whatsapp")
@Tag(name = "WhatsApp Webhooks", description = "Recibe notificaciones de Meta WhatsApp Cloud API")
public class WhatsAppWebhookController {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final String SIGNATURE_PREFIX = "sha256=";

    @Value("${whatsapp.verify-token:}")
    private String verifyToken;

    @Value("${whatsapp.app-secret:}")
    private String appSecret;

    @Value("${whatsapp.webhook.verify-signature:true}")
    private boolean verifySignature;

    private final CitaRepository citaRepository;
    private final WhatsAppCloudService whatsAppCloudService;
    private final ObjectMapper objectMapper;

    public WhatsAppWebhookController(
            CitaRepository citaRepository,
            WhatsAppCloudService whatsAppCloudService,
            ObjectMapper objectMapper
    ) {
        this.citaRepository = citaRepository;
        this.whatsAppCloudService = whatsAppCloudService;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public ResponseEntity<String> verifyWebhook(
            @RequestParam("hub.mode") String mode,
            @RequestParam("hub.verify_token") String token,
            @RequestParam("hub.challenge") String challenge) {

        if (verifyToken == null || verifyToken.isBlank()) {
            log.warn("Webhook verify-token no configurado; rechazando verificación.");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        boolean tokenMatches = token != null && MessageDigest.isEqual(
                verifyToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8)
        );

        if ("subscribe".equals(mode) && tokenMatches) {
            log.info("Webhook verificado con éxito.");
            return ResponseEntity.ok(challenge);
        } else {
            log.warn("Fallo al verificar el webhook.");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
    }

    @PostMapping
    @SuppressWarnings("unchecked")
    @org.springframework.transaction.annotation.Transactional
    public ResponseEntity<Void> receiveMessage(
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signatureHeader,
            @RequestBody String rawPayload) {

        if (verifySignature) {
            if (appSecret == null || appSecret.isBlank()) {
                log.error("whatsapp.app-secret no está configurado con verify-signature activo; rechazando webhook.");
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }
            if (!isValidSignature(rawPayload, signatureHeader, appSecret)) {
                log.warn("Firma X-Hub-Signature-256 inválida o ausente en webhook de WhatsApp.");
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }
        }

        try {
            Map<String, Object> payload = objectMapper.readValue(rawPayload, new TypeReference<>() {});

            List<Map<String, Object>> entry = (List<Map<String, Object>>) payload.get("entry");
            if (entry == null || entry.isEmpty()) return ResponseEntity.ok().build();

            List<Map<String, Object>> changes = (List<Map<String, Object>>) entry.get(0).get("changes");
            if (changes == null || changes.isEmpty()) return ResponseEntity.ok().build();

            Map<String, Object> value = (Map<String, Object>) changes.get(0).get("value");
            if (value == null) return ResponseEntity.ok().build();

            List<Map<String, Object>> messages = (List<Map<String, Object>>) value.get("messages");
            if (messages == null || messages.isEmpty()) return ResponseEntity.ok().build();

            Map<String, Object> message = messages.get(0);
            String from = (String) message.get("from");
            String type = (String) message.get("type");

            String contextId = null;
            if (message.containsKey("context")) {
                Map<String, Object> context = (Map<String, Object>) message.get("context");
                contextId = (String) context.get("id"); // WAMID original
            }

            String botonId = null;
            String texto = null;

            if ("button".equals(type) && message.containsKey("button")) {
                Map<String, Object> button = (Map<String, Object>) message.get("button");
                botonId = (String) button.get("payload");
                texto = (String) button.get("text");
            } else if ("text".equals(type) && message.containsKey("text")) {
                Map<String, Object> textObj = (Map<String, Object>) message.get("text");
                texto = (String) textObj.get("body");
                botonId = texto;
            }

            if (from == null || botonId == null) {
                return ResponseEntity.ok().build();
            }

            log.debug("Mensaje de WhatsApp recibido de {} (Context: {}). Payload: {}", maskPhone(from), contextId, botonId);

            // Inyectamos el context para auditoría
            SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("WHATSAPP_PACIENTE:" + from, null, Collections.emptyList())
            );

            Cita citaDestino = null;
            if (contextId != null) {
                citaDestino = citaRepository.findByWamidUltimoMensaje(contextId).orElse(null);
            }
            if (citaDestino == null) {
                citaDestino = citaRepository.findProximaCitaPorTelefono(from, LocalDateTime.now().minusHours(2)).orElse(null);
            }

            if (citaDestino == null) {
                log.warn("No se encontró cita programada para remitente {} y WAMID {}", maskPhone(from), contextId);
                return ResponseEntity.ok().build(); // Contestamos 200 siempre a Meta
            }

            String respuesta = botonId.toUpperCase();
            if (respuesta.contains("CONFIRMAR") || respuesta.contains("CONFIRMAR_CITA") || respuesta.contains("SI") || respuesta.contains("SÍ")) {
                log.info("Cita ID {} confirmada por WhatsApp.", citaDestino.getIdCita());
                citaDestino.setConfirmadaWhatsapp(true);
                citaRepository.save(citaDestino);
                whatsAppCloudService.enviarMensajeTextoLibre(
                    citaDestino.getClinica(), from, "¡Gracias! Tu cita ha quedado confirmada. Te esperamos."
                );
            } else if (respuesta.contains("CANCELAR") || respuesta.contains("CANCELAR_CITA") || respuesta.contains("NO PUEDO")) {
                String telRecepcion = citaDestino.getClinica().getTelefonoAtencionHumana();
                if (telRecepcion == null || telRecepcion.isBlank()) {
                    telRecepcion = citaDestino.getClinica().getTelefono();
                }
                String mensajeAtencion = "Vaya, lamentamos que no puedas asistir. Por favor, contacta con recepción al " +
                                         telRecepcion + " o a través del enlace https://wa.me/" + telRecepcion.replace("+", "").replace(" ", "") +
                                         " para reagendar tu cita lo antes posible.";
                whatsAppCloudService.enviarMensajeTextoLibre(citaDestino.getClinica(), from, mensajeAtencion);
            } else {
                log.debug("Mensaje de WhatsApp no reconocido como acción de confirmación/cancelación (Context: {}).", contextId);
            }

        } catch (Exception e) {
            log.error("Error al procesar webhook de WhatsApp: {}", e.getMessage(), e);
        } finally {
            SecurityContextHolder.clearContext();
        }

        return ResponseEntity.ok().build();
    }

    private boolean isValidSignature(String payload, String signatureHeader, String secret) {
        if (payload == null || signatureHeader == null || !signatureHeader.startsWith(SIGNATURE_PREFIX)) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            SecretKeySpec secretKeySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256);
            mac.init(secretKeySpec);
            byte[] computedHash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            String expectedSignature = SIGNATURE_PREFIX + HexFormat.of().formatHex(computedHash);

            return MessageDigest.isEqual(
                    expectedSignature.getBytes(StandardCharsets.UTF_8),
                    signatureHeader.getBytes(StandardCharsets.UTF_8)
            );
        } catch (Exception e) {
            log.error("Error calculando firma HMAC-SHA256 del webhook de WhatsApp: {}", e.getMessage());
            return false;
        }
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() <= 4) {
            return "****";
        }
        return "***" + phone.substring(phone.length() - 4);
    }
}
