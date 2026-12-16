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

    public Form source(Member supervisor, Integer version) {
        supervisor.require("supervisor");
        Form form = forms.get(supervisor.company.id(), version);
        if ((version == null) != (form == null)) throw new BusinessException(VALIDATION_FAILED);
        return form;
    }

    public Response save(String token, UUID key, Input input) {
        Member m = sessions.current(token);
        m.require("company_admin");
        if (key != null)
            return sessions.once(
                    m, "form", key, input, Response.class, () -> write(m.company.id(), input, true));
        return write(m.company.id(), input, false);
    }

    private Response write(String company, Input input, boolean create) {
        companies.lockById(Long.valueOf(company));
        Form latest = forms.get(company, null);
        if (create && latest != null) throw new BusinessException(FORM_EXISTS);
        if (create != (input.baseVersionNo() == null))
            throw new BusinessException(VALIDATION_FAILED);
        if (!create && (latest == null || latest.versionNo() != input.baseVersionNo()))
            throw new BusinessException(STALE_VERSION);
        if (input.sections().isEmpty()) throw new BusinessException(FORM_EMPTY);
        var sections = new ArrayList<Form.Section>();
        for (var s : input.sections()) {
            if (s.questions().isEmpty()) throw new BusinessException(FORM_EMPTY);
            var questions = new ArrayList<Form.Question>();
            for (var q : s.questions())
                questions.add(
                        new Form.Question(
                                Long.toString(forms.next()), questions.size() + 1, q.text(), q.required()));
            sections.add(new Form.Section(sections.size() + 1, s.name(), List.copyOf(questions)));
        }
        var form =
                new Form(
                        create ? 1 : latest.versionNo() + 1, sessions.now(), List.copyOf(sections));
        forms.save(new FormVersion(company, form));
        return new Response(form);
    }
}
