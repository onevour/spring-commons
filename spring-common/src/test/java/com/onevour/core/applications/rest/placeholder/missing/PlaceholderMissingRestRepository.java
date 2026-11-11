package com.onevour.core.applications.rest.placeholder.missing;

import com.onevour.core.applications.rest.annotations.Delete;
import com.onevour.core.applications.rest.annotations.Get;
import com.onevour.core.applications.rest.repository.RestRepository;

public interface PlaceholderMissingRestRepository extends RestRepository {

    @Get(key = "${test.ph.base}", url = "/present")
    String present();

    @Delete(key = "${test.ph.base}", url = "${test.ph.absent.path}")
    String missingPath();
}
