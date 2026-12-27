package com.karnaclinic.dto;

import lombok.Data;

/** Admin request body toggling a doctor's account {@code active} state. */
@Data
public class DoctorActiveRequestDTO {
    private Boolean active;
}
