package com.nagalge.domain.form.repository;

import com.nagalge.domain.form.entity.*;
import org.springframework.data.jpa.repository.*;

public interface FormRepository extends JpaRepository<FormVersion, Long> {
    FormVersion findFirstByCompanyIdOrderByVersionNoDesc(String company);
    FormVersion findByCompanyIdAndVersionNo(String company, int version);

    @Query(value = "select nextval('form_question_id')", nativeQuery = true)
    long next();

    default Form get(String company, Integer version) {
        FormVersion row = version == null ? findFirstByCompanyIdOrderByVersionNoDesc(company)
                : findByCompanyIdAndVersionNo(company, version);
        return row == null ? null : row.view();
    }
}
