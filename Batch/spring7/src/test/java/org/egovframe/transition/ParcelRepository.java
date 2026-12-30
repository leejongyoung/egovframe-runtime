package org.egovframe.transition;

import java.util.List;

import org.egovframe.rte.psl.data.jpa.repository.EgovCrudRepository;
import org.springframework.data.jpa.repository.Query;

interface ParcelRepository extends EgovCrudRepository<Parcel, Long> {
    @Query("select p.name from Parcel p where p.deletedDate is null and p.name = ?1 order by p.id")
    List<String> activeNames(String name);
}
