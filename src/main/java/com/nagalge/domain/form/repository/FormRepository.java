package com.nagalge.domain.form.repository;

import com.nagalge.domain.form.entity.*;
import org.springframework.data.jpa.repository.*;

public interface FormRepository extends JpaRepository<FormVersion, Long> {
    FormVersion findFirstByCompanyIdOrderByVersionNoDesc(String company);
    FormVersion findByCompanyIdAndVersionNo(String company, int version);

    default FormVersion find(String company, Integer version) {
        return version == null ? findFirstByCompanyIdOrderByVersionNoDesc(company)
                : findByCompanyIdAndVersionNo(company, version);
    }

    default Form get(String company, Integer version) {
        FormVersion row = find(company, version);
        return row == null ? null : row.view();
    }
}
