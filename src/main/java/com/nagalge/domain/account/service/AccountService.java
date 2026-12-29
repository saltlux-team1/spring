package com.nagalge.domain.account.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.global.exception.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/** 계정을 찾고 만든다. 서버를 켤 때 슈퍼어드민도 만든다 */
@Service
@Transactional
public class AccountService implements UserDetailsService, ApplicationRunner {
    private static final int MAX_PASSWORD_BYTES = 72;    // BCrypt는 72바이트까지만 받는다
    private static final String UNIQUE_VIOLATION = "23505";    // PostgreSQL의 중복 오류 코드

    private final AccountRepository accountRepository;
    private final PasswordEncoder passwordEncoder;
    private final String adminEmail;
    private final String adminPassword;

    public AccountService(AccountRepository accountRepository, PasswordEncoder passwordEncoder,
            @Value("${nagalge.admin.email:}") String email,
            @Value("${nagalge.admin.password:}") String password) {
        this.accountRepository = accountRepository;
        this.passwordEncoder = passwordEncoder;
        this.adminEmail = email;
        this.adminPassword = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!adminEmail.isBlank() && !adminPassword.isBlank() && find(adminEmail) == null) {
            create(adminEmail, null, adminPassword);
        }
    }

    public Member find(String email) {
        return accountRepository.findByEmail(email.toLowerCase(Locale.ROOT));
    }

    public Member create(String email, Member.Company company, String password) {
        if (password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
        try {
            return accountRepository.save(
                    new Member(email.toLowerCase(Locale.ROOT), company, passwordEncoder.encode(password)));
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            // 다른 초대 링크로 같은 이메일이 먼저 가입된 경우
            if (ex.getMostSpecificCause() instanceof java.sql.SQLException sql
                    && UNIQUE_VIOLATION.equals(sql.getSQLState())) {
                throw new BusinessException(ErrorCode.ACCOUNT_EXISTS);
            }
            throw ex;
        }
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String email) {
        Member member = find(email);
        if (member == null) throw new UsernameNotFoundException("INVALID_CREDENTIALS");
        return User.withUsername(member.id()).password(member.passwordHash())
                .authorities(member.menus().toArray(String[]::new)).build();
    }
}
