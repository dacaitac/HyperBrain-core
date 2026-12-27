package com.hyperbrain.sync.domain.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.hyperbrain.sync.domain.model.NotionCyclePage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NotionPlan2027MappingTest {

    @Test
    @DisplayName("the new Notion types keep their identity instead of falling back to Phase or Task")
    void maps_new_types() {
        assertThat(NotionCycleInboundMapper.mapType("Area")).isEqualTo("AREA");
        assertThat(NotionCycleInboundMapper.mapType("Visión")).isEqualTo("VISION");
        assertThat(NotionTaskInboundMapper.mapType("Ticket")).isEqualTo("TICKET");
    }

    @Test
    @DisplayName("Estado wins over the Inactive checkbox, which only applies when Estado is empty")
    void maps_cycle_status() {
        assertThat(NotionCycleInboundMapper.mapStatus(page(true, "Pausado"))).isEqualTo("PAUSED");
        assertThat(NotionCycleInboundMapper.mapStatus(page(false, "Abandonado"))).isEqualTo("ABANDONED");
        assertThat(NotionCycleInboundMapper.mapStatus(page(true, null))).isEqualTo("COMPLETED");
        assertThat(NotionCycleInboundMapper.mapStatus(page(false, null))).isEqualTo("ACTIVE");
    }

    private static NotionCyclePage page(boolean inactive, String status) {
        return new NotionCyclePage("page", null, false, "name", "Phase", null, null, inactive, null, status);
    }
}
