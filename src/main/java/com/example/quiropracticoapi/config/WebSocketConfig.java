package com.example.quiropracticoapi.config;

import com.example.quiropracticoapi.service.impl.CustomUserDetailsService;
import com.example.quiropracticoapi.service.impl.JwtService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.security.Principal;
import java.util.Arrays;

@Slf4j
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;

    @Value("${cors.allowed-origins:http://localhost:*,http://127.0.0.1:*}")
    private String corsAllowedOrigins;

    @Autowired
    public WebSocketConfig(JwtService jwtService, CustomUserDetailsService userDetailsService) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        // Habilita un broker en memoria. Envía mensajes al cliente a todos los destinos con el prefijo /topic
        config.enableSimpleBroker("/topic");
        // Prefijo para los mensajes enviados DESDE el cliente hacia el servidor (@MessageMapping methods)
        config.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        String[] origins = Arrays.stream(corsAllowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);

        // El endpoint donde el cliente iniciará la conexión WebSocket (restringido a los orígenes CORS permitidos)
        registry.addEndpoint("/ws-kiosk")
                .setAllowedOriginPatterns(origins);
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
                if (accessor == null || accessor.getCommand() == null) {
                    return message;
                }

                StompCommand command = accessor.getCommand();

                if (StompCommand.CONNECT.equals(command)) {
                    String authHeader = accessor.getFirstNativeHeader("Authorization");
                    if (authHeader == null) {
                        authHeader = accessor.getFirstNativeHeader("authorization");
                    }

                    if (authHeader != null && authHeader.startsWith("Bearer ")) {
                        String jwt = authHeader.substring(7).trim();
                        if (jwt.isEmpty()) {
                            log.warn("Conexión STOMP rechazada: token Bearer vacío");
                            throw new MessageDeliveryException(message, "Token JWT ausente o inválido");
                        }

                        try {
                            String username = jwtService.extractUsername(jwt);
                            if (username == null) {
                                throw new MessageDeliveryException(message, "Token JWT inválido");
                            }

                            UserDetails userDetails = userDetailsService.loadUserByUsername(username);
                            if (!jwtService.isTokenValid(jwt, userDetails)
                                    || !userDetails.isEnabled()
                                    || !userDetails.isAccountNonLocked()) {
                                log.warn("Conexión STOMP rechazada: token inválido o cuenta no activa/bloqueada");
                                throw new MessageDeliveryException(message, "Token JWT inválido o cuenta bloqueada");
                            }

                            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                                    userDetails,
                                    null,
                                    userDetails.getAuthorities()
                            );
                            accessor.setUser(auth);
                        } catch (MessageDeliveryException ex) {
                            throw ex;
                        } catch (Exception ex) {
                            log.warn("Conexión STOMP rechazada por error al validar JWT: {}", ex.getMessage());
                            throw new MessageDeliveryException(message, "Token JWT inválido o expirado");
                        }
                    } else {
                        // Solo permitir si el handshake HTTP ya estableció un usuario autenticado válido
                        Principal existingUser = accessor.getUser();
                        boolean authenticated = existingUser instanceof Authentication auth && auth.isAuthenticated()
                                && !"anonymousUser".equals(auth.getPrincipal());
                        if (!authenticated) {
                            log.warn("Conexión STOMP rechazada: falta cabecera Authorization Bearer");
                            throw new MessageDeliveryException(message, "Autenticación requerida para conectar al WebSocket");
                        }
                    }
                } else if (StompCommand.SUBSCRIBE.equals(command) || StompCommand.SEND.equals(command)) {
                    Principal user = accessor.getUser();
                    boolean authenticated = user instanceof Authentication auth && auth.isAuthenticated()
                            && !"anonymousUser".equals(auth.getPrincipal());
                    if (!authenticated) {
                        log.warn("Frame STOMP {} rechazado: sesión no autenticada", command);
                        throw new MessageDeliveryException(message, "Sesión WebSocket no autenticada");
                    }
                }

                return message;
            }
        });
    }
}
