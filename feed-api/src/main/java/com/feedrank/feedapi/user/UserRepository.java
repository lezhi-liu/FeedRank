package com.feedrank.feedapi.user;

import java.util.Optional;
import org.springframework.data.repository.Repository;

public interface UserRepository extends Repository<User, Long> {

    Optional<User> findByDemoTokenSha256(String demoTokenSha256);
}
