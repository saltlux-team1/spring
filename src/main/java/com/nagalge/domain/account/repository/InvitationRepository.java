package com.nagalge.domain.account.repository;

import com.nagalge.domain.account.entity.Invitation;

import org.springframework.stereotype.Repository;

import java.util.*;

@Repository
public class InvitationRepository {
    private final Map<String, Invitation> invitations = new LinkedHashMap<>();

    public void save(Invitation invitation) {
        invitations.put(invitation.id, invitation);
    }

    public Collection<Invitation> all() {
        return invitations.values();
    }

    public Invitation find(String id) {
        return invitations.get(id);
    }

    public Invitation byToken(String token) {
        String hash = Invitation.digest(token);
        return all().stream().filter(i -> i.matches(hash)).findFirst().orElse(null);
    }
}
