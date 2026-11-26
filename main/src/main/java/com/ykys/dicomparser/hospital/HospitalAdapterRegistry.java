package com.ykys.dicomparser.hospital;

import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * 医院适配器注册表：code → 适配器。
 * 未登记的医院走 DefaultHospitalAdapter（现网通用语义）。
 */
@Component
public class HospitalAdapterRegistry {

    private final Map<String, HospitalAdapter> byHospitalCode = new HashMap<>();
    private final DefaultHospitalAdapter defaultAdapter;

    public HospitalAdapterRegistry(PathSafetyPolicy pathSafetyPolicy,
                                   Xxx2HospitalAdapter xxx2,
                                   Xxx11HospitalAdapter xxx11) {
        this.defaultAdapter = new DefaultHospitalAdapter(pathSafetyPolicy);
        byHospitalCode.put("xxx2", xxx2);
        byHospitalCode.put("xxx6", xxx11);
        byHospitalCode.put("xxx7", xxx11);
        byHospitalCode.put("xxx8", xxx11);
    }

    public HospitalAdapter forHospitalCode(String hospitalCode) {
        HospitalAdapter adapter = byHospitalCode.get(hospitalCode);
        return adapter != null ? adapter : defaultAdapter;
    }
}
