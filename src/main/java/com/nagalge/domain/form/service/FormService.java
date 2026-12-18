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

@Service
@Transactional
public class FormService {
    private final Sessions sessions;
    private final FormRepository forms;
    private final CompanyRepository companies;

    public FormService(Sessions sessions, FormRepository forms, CompanyRepository companies) {
        this.companies = companies;
        this.sessions = sessions;
        this.forms = forms;
    }

    public Response read(String token) {
        Member m = sessions.current(token);
        if (!m.has("company_admin")) m.require("supervisor");
        return new Response(forms.get(m.company.id(), null));
    }

    public FormVersion source(Member supervisor, Integer version) {
        supervisor.require("supervisor");
        FormVersion form = forms.find(supervisor.company.id(), version);
        if ((version == null) != (form == null)) throw new BusinessException(VALIDATION_FAILED);
        return form;
    }

    public Response save(String token, UUID key, Input input) {
        Member m = sessions.current(token);
        m.require("company_admin");
        if (key != null)
            return sessions.once(
                    m, "form", key, input, Response.class, () -> write(m, input, true));
        return write(m, input, false);
    }

    private Response write(Member m, Input input, boolean create) {
        String company = m.company.id();
        companies.lockById(Long.valueOf(company));
        Form latest = forms.get(company, null);
        if (create && latest != null) throw new BusinessException(FORM_EXISTS);
        if (create != (input.baseVersionNo() == null))
            throw new BusinessException(VALIDATION_FAILED);
        if (!create && (latest == null || latest.versionNo() != input.baseVersionNo()))
            throw new BusinessException(STALE_VERSION);
        if (input.sections().isEmpty()) throw new BusinessException(FORM_EMPTY);
        var version =
                new FormVersion(company, m.id(), create ? 1 : latest.versionNo() + 1, sessions.now());
        int section = 0;
        for (var s : input.sections()) {
            if (s.questions().isEmpty()) throw new BusinessException(FORM_EMPTY);
            section++;
            int question = 0;
            for (var q : s.questions()) version.add(section, s.name(), ++question, q.text(), q.required());
        }
        return new Response(forms.save(version).view());
    }
}
