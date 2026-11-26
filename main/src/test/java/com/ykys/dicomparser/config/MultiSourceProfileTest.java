package com.ykys.dicomparser.config;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MultiSourceProfileTest {
    @Test void keepsPrimaryAndCanResolveBackFromAnArchiveProfile() {
        HospitalProfile profile = config(source("old", "OLD"), source("archive", "ARCHIVE"))
                .buildProfiles().get("xxx1");
        assertEquals("PRIMARY", profile.getDiscovery().getFtpCode());
        assertEquals("", profile.getDiscovery().getSourceId());
        assertEquals("OLD", profile.forSource("old").getDiscovery().getFtpCode());
        assertEquals("PRIMARY", profile.forSource("old").forSource("").getDiscovery().getFtpCode());
        assertEquals("ARCHIVE", profile.forSource("old").forSource("archive").getDiscovery().getFtpCode());
        assertTrue(profile.forSource("old").isMultiSource());
        assertThrows(IllegalStateException.class, () -> profile.forSource("removed"));
    }

    @Test void rejectsDuplicateIdsEndpointsAndUnstableSourceNames() {
        assertThrows(IllegalStateException.class, () -> config(source("old", "OLD"), source("old", "ARCHIVE")).buildProfiles());
        assertThrows(IllegalStateException.class, () -> config(source("old", "PRIMARY")).buildProfiles());
        assertThrows(IllegalStateException.class, () -> config(source("", "OLD")).buildProfiles());
        assertThrows(IllegalStateException.class, () -> config(source("../archive", "OLD")).buildProfiles());
    }

    @Test void validatesEachSourceScanningDepth() {
        HospitalProfileProperties.Overrides.Discovery bad = source("old", "OLD");
        bad.setChunkDepth(5); bad.setStudyDirDepth(2);
        assertThrows(IllegalStateException.class, () -> config(bad).buildProfiles());
    }

    private HospitalProfileProperties config(HospitalProfileProperties.Overrides.Discovery... sources) {
        HospitalProfileProperties properties = new HospitalProfileProperties();
        HospitalProfileProperties.Overrides hospital = new HospitalProfileProperties.Overrides();
        hospital.setDiscovery(source(null, "PRIMARY"));
        hospital.setAdditionalSources(Arrays.asList(sources));
        properties.setHospitals(Collections.singletonMap("xxx1", hospital));
        return properties;
    }

    private HospitalProfileProperties.Overrides.Discovery source(String id, String ftp) {
        HospitalProfileProperties.Overrides.Discovery d = new HospitalProfileProperties.Overrides.Discovery();
        d.setSourceId(id); d.setFtpCode(ftp); return d;
    }
}
