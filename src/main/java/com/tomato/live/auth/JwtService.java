package com.tomato.live.auth;

import com.tomato.live.common.config.TomatoProperties;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class JwtService {

    private final JwtEncoder jwtEncoder;
    private final TomatoProperties.Jwt jwtProps;

    public JwtService(JwtEncoder jwtEncoder, TomatoProperties properties) {
        this.jwtEncoder = jwtEncoder;
        this.jwtProps = properties.jwt();
    }

    public String issueToken(UUID actorId, Role role) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(jwtProps.issuer())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(jwtProps.ttlSeconds()))
                .subject(actorId.toString())
                .claim("roles", List.of(role.name()))
                .build();

        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
