package org.earnlumens.mediastore.infrastructure.persistence.user.adapter;

import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.domain.user.repository.UserRepository;
import org.earnlumens.mediastore.infrastructure.persistence.user.entity.UserEntity;
import org.earnlumens.mediastore.infrastructure.persistence.user.mapper.UserMapper;
import org.earnlumens.mediastore.infrastructure.persistence.user.repository.UserMongoRepository;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.core.schema.JsonSchemaObject;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class UserRepositoryImpl implements UserRepository {

    private static final FindAndModifyOptions RETURN_PREVIOUS = FindAndModifyOptions.options().returnNew(false);

    private final UserMongoRepository userMongoRepository;
    private final UserMapper userMapper;
    private final MongoTemplate mongoTemplate;

    public UserRepositoryImpl(UserMongoRepository userMongoRepository, UserMapper userMapper,
                              MongoTemplate mongoTemplate) {
        this.userMongoRepository = userMongoRepository;
        this.userMapper = userMapper;
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public List<User> findAllById(List<String> ids) {
        return userMongoRepository.findAllById(ids)
                .stream()
                .map(userMapper::toModel)
                .toList();
    }

    @Override
    public Optional<User> findByUsername(String username) {
        return userMongoRepository.findByUsernameIgnoreCase(username)
                .map(userMapper::toModel);
    }

    @Override
    public Boolean existsByUsername(String username) {
        return userMongoRepository.existsByUsernameIgnoreCase(username);
    }

    @Override
    public Optional<User> findByOauthUserId(String oauthUserId) {
        return userMongoRepository.findByOauthUserId(oauthUserId)
                .map(userMapper::toModel);
    }

    @Override
    public Boolean existsByOauthUserId(String oauthUserId) {
        return userMongoRepository.existsByOauthUserId(oauthUserId);
    }

    @Override
    public User save(User user) {
        UserEntity entity = userMapper.toEntity(user);
        UserEntity saved = userMongoRepository.save(entity);
        return userMapper.toModel(saved);
    }

    @Override
    public Optional<User> consumeTempUUID(String tempUUID, Instant issuedNotBefore) {
        Update update = new Update().unset("tempUUID").unset("tempUUIDCreatedAt");
        return Optional.ofNullable(mongoTemplate.findAndModify(
                        tempUUIDRedemptionQuery(tempUUID, issuedNotBefore), update, RETURN_PREVIOUS, UserEntity.class))
                .map(userMapper::toModel);
    }

    static Query tempUUIDRedemptionQuery(String tempUUID, Instant issuedNotBefore) {
        // $type must be explicit: the planner only picks the partial idx_user_temp_uuid if the query implies its filter.
        return Query.query(Criteria.where("tempUUID").is(tempUUID).type(JsonSchemaObject.Type.stringType())
                .and("tempUUIDCreatedAt").gte(issuedNotBefore));
    }
}
