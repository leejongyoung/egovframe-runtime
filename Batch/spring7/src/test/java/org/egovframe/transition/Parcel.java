package org.egovframe.transition;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import org.egovframe.rte.psl.data.jpa.entity.EgovSoftDeletableEntity;

@Entity
class Parcel extends EgovSoftDeletableEntity {
    @Id @GeneratedValue
    Long id;
    String name;

    protected Parcel() {
    }

    Parcel(String name) {
        this.name = name;
    }
}
