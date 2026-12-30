package com.nagalge.domain.form.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.dto.AccountDto.*;
import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.*;
import com.nagalge.domain.form.dto.FormDto.*;
import com.nagalge.domain.form.entity.*;
import com.nagalge.domain.account.repository.CompanyRepository;
import com.nagalge.domain.form.repository.FormRepository;
import com.nagalge.global.exception.BusinessException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

/** 회사의 표준 양식을 보여 주고 버전으로 저장한다 (API-011~013) */
@Service
@Transactional
public class FormService {
    private static final int FIRST_VERSION = 1;

    private final Sessions sessions;
    private final FormRepository formRepository;
    private final CompanyRepository companyRepository;

    public FormService(Sessions sessions, FormRepository formRepository, CompanyRepository companyRepository) {
        this.companyRepository = companyRepository;
        this.sessions = sessions;
        this.formRepository = formRepository;
    }

    /** API-011 표준 양식 보기 */
    public Response get(String memberId) {
        Member member = sessions.current(memberId);
        if (!member.has(Member.COMPANY_ADMIN)) member.checkRole(Member.SUPERVISOR);
        return new Response(formRepository.get(member.company.id(), null));
    }

    public FormVersion source(Member supervisor, Integer version) {
        supervisor.checkRole(Member.SUPERVISOR);
        FormVersion form = formRepository.find(supervisor.company.id(), version);
        if ((version == null) != (form == null)) throw new BusinessException(VALIDATION_FAILED);
        return form;
    }

    /** API-012 표준 양식 만들기 */
    public Response create(String memberId, UUID key, Input input) {
        Member member = sessions.current(memberId);
        member.checkRole(Member.COMPANY_ADMIN);
        return sessions.once(
                member, "form", key, input, Response.class, () -> saveVersion(member, input, true));
    }

    /** API-013 표준 양식 고치기 (새 버전) */
    public Response update(String memberId, Input input) {
        Member member = sessions.current(memberId);
        member.checkRole(Member.COMPANY_ADMIN);
        return saveVersion(member, input, false);
    }

    private Response saveVersion(Member member, Input input, boolean create) {
        String company = member.company.id();
        companyRepository.lockById(Long.valueOf(company));
        Form latest = formRepository.get(company, null);
        if (create && latest != null) throw new BusinessException(FORM_EXISTS);
        if (create != (input.baseVersionNo() == null)) {
            throw new BusinessException(VALIDATION_FAILED);
        }
        if (!create && (latest == null || latest.versionNo() != input.baseVersionNo())) {
            throw new BusinessException(STALE_VERSION);
        }
        if (input.sections().isEmpty()) throw new BusinessException(FORM_EMPTY);
        var version = new FormVersion(
                company, member.id(), create ? FIRST_VERSION : latest.versionNo() + 1, sessions.now());
        int sectionOrder = 0;
        for (var section : input.sections()) {
            if (section.questions().isEmpty()) throw new BusinessException(FORM_EMPTY);
            sectionOrder++;
            int questionOrder = 0;
            for (var question : section.questions()) {
                version.add(sectionOrder, section.name(), ++questionOrder, question.text(), question.required());
            }
        }
        return new Response(formRepository.save(version).view());
    }
}
