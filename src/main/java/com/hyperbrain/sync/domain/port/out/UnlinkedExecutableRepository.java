package com.hyperbrain.sync.domain.port.out;

import com.hyperbrain.sync.domain.model.CoreExecutable;

import java.util.List;

/** Outbound port: rows that have no counterpart yet in an external system. */
public interface UnlinkedExecutableRepository {

    /**
     * @param externalSystem e.g. {@code "APPLE"}
     * @return the executables without a mapping to that system
     */
    List<CoreExecutable> findWithoutMapping(String externalSystem);
}
