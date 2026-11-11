package com.onevour.core.applications.rest.placeholder.ok;

import com.onevour.core.applications.rest.annotations.Get;
import com.onevour.core.applications.rest.annotations.Post;
import com.onevour.core.applications.rest.repository.RestRepository;

public interface PlaceholderOkRestRepository extends RestRepository {

    @Get(key = "${test.ph.base}", url = "/present")
    String present();

    @Post(key = "${test.ph.absent.base:http://localhost:2}", url = "${test.ph.absent.path:/fallback}")
    String withDefault(String body);

    @Get(url = "http://localhost:3/raw/{id}")
    String literal();
}
