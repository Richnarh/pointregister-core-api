package com.pointregister.factory;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Entity;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import jakarta.persistence.TransactionRequiredException;
import jakarta.persistence.Tuple;
import jakarta.persistence.TupleElement;
import jakarta.validation.constraints.NotNull;
import org.hibernate.Session;

import java.sql.PreparedStatement;
import java.util.*;
import java.util.function.Function;

public class QueryBuilder<T> {

    private final EntityManager entityManager;
    private final Class<T> clazz;
    private final List<FieldCondition> conditions = new ArrayList<>();
    private final List<JoinCondition> joins = new ArrayList<>();
    private final List<String> groupByFields = new ArrayList<>();
    private final List<FieldCondition> havingConditions = new ArrayList<>();
    private final Map<String, Object> extraParams = new LinkedHashMap<>();
    // names bound through params(Map): skipped when the query doesn't use them
    private final Set<String> sharedParams = new HashSet<>();
    private final List<SelectItem> selectItems = new ArrayList<>();
    private boolean selectDistinct = false;
    private String pendingHavingLogicalOperator;

    private final List<String> orderByClauses = new ArrayList<>();
    private Integer firstResult;
    private Integer maxResults;
    private String nativeSqlQuery;
    private String mainAlias = "e";
    private String pendingLogicalOperator;
    private int paramCounter = 1;
    private boolean deleteMode = false;
    private FlushModeType flushMode;
    private LockModeType lockMode;

    private record SelectItem(String expression, String alias) {
    }

    private final Deque<Boolean> notStack = new ArrayDeque<>();
    private boolean currentNot = false;

    public QueryBuilder(EntityManager entityManager, Class<T> clazz) {
        this.entityManager = entityManager;
        this.clazz = clazz;
        this.notStack.push(false);
    }

    /**
     * A native SQL query whose rows come back as {@link Row}s: {@code QueryBuilder.sql(em, "SELECT ...").param(...).list()}.
     * Native SQL skips the {@code @TenantId} filter, so tenant-owned tables must be filtered by {@code organization_id}
     * in the SQL itself.
     */
    public static QueryBuilder<Row> sql(EntityManager entityManager, String sql) {
        return new QueryBuilder<>(entityManager, Row.class).nativeQuery(sql);
    }

    public QueryBuilder<T> select(String... fields) {
        selectItems.clear();
        selectDistinct = false;
        if (fields != null) {
            for (String field : fields) {
                if (field != null && !field.isBlank()) {
                    selectItems.add(new SelectItem(normalizeSelectExpression(field.trim()), null));
                }
            }
        }
        return this;
    }

    public QueryBuilder<T> selectDistinct(String... fields) {
        select(fields);
        this.selectDistinct = true;
        return this;
    }

    public QueryBuilder<T> addSelect(String expression) {
        return addSelect(expression, null);
    }

    public QueryBuilder<T> addSelect(String expression, String alias) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("Select expression cannot be blank");
        }
        selectItems.add(new SelectItem(normalizeSelectExpression(expression.trim()), alias));
        return this;
    }

    public QueryBuilder<T> and() { this.pendingLogicalOperator = "AND"; return this; }
    public QueryBuilder<T> or()  { this.pendingLogicalOperator = "OR";  return this; }
    public QueryBuilder<T> not() { this.currentNot = true; return this; }

    /**
     * Opens a group. It joins what came before with the operator pending now ({@link #or()}/{@link #and()} just before
     * {@code begin()}, AND by default), not with any operator used inside the group.
     */
    public QueryBuilder<T> begin() {
        conditions.add(FieldCondition.groupStart(currentNot, determineLogicalOperator()));
        pendingLogicalOperator = null;
        notStack.push(currentNot);
        currentNot = false;
        return this;
    }

    public QueryBuilder<T> end() {
        if (notStack.size() <= 1) throw new IllegalStateException("Mismatched .end()");
        conditions.add(FieldCondition.groupEnd());
        notStack.pop();
        currentNot = Boolean.TRUE.equals(notStack.peek());
        return this;
    }

    public QueryBuilder<T> whereIsNull(String field) {
        String logicalOp = determineLogicalOperator();
        conditions.add(new FieldCondition(null, field, " IS NULL", null, null, logicalOp, currentNot));
        resetPendingState();
        return this;
    }

    public QueryBuilder<T> whereIsNotNull(String field) {
        String logicalOp = determineLogicalOperator();
        conditions.add(new FieldCondition(null, field, " IS NOT NULL", null, null, logicalOp, currentNot));
        resetPendingState();
        return this;
    }

    public QueryBuilder<T> selectCount() {
        return addSelect("COUNT(" + mainAlias + ")", "cnt");
    }

    public QueryBuilder<T> selectCount(String field) {
        return selectCount(field, "cnt");
    }

    public QueryBuilder<T> selectCount(String field, String alias) {
        return addSelect("COUNT(" + qualify(field) + ")", alias);
    }

    public QueryBuilder<T> selectCountDistinct(String field) {
        return selectCountDistinct(field, "cnt");
    }

    public QueryBuilder<T> selectCountDistinct(String field, String alias) {
        return addSelect("COUNT(DISTINCT " + qualify(field) + ")", alias);
    }

    public QueryBuilder<T> selectSum(String field) {
        return selectSum(field, null);
    }

    public QueryBuilder<T> selectSum(String field, String alias) {
        return addSelect("SUM(" + qualify(field) + ")", alias);
    }

    public QueryBuilder<T> selectAvg(String field) {
        return selectAvg(field, null);
    }

    public QueryBuilder<T> selectAvg(String field, String alias) {
        return addSelect("AVG(" + qualify(field) + ")", alias);
    }

    public QueryBuilder<T> selectMin(String field) {
        return selectMin(field, null);
    }

    public QueryBuilder<T> selectMin(String field, String alias) {
        return addSelect("MIN(" + qualify(field) + ")", alias);
    }

    public QueryBuilder<T> selectMax(String field) {
        return selectMax(field, null);
    }

    public QueryBuilder<T> selectMax(String field, String alias) {
        return addSelect("MAX(" + qualify(field) + ")", alias);
    }

    /** Generic aggregate */
    public QueryBuilder<T> selectAggregate(String function, String field) {
        return selectAggregate(function, field, null);
    }

    public QueryBuilder<T> selectAggregate(String function, String field, String alias) {
        return addSelect(function.toUpperCase() + "(" + qualify(field) + ")", alias);
    }
    public QueryBuilder<T> andWhere(String field, Object value) { return and().where(field, value); }
    public QueryBuilder<T> andWhere(String field, String op, Object value){ return and().where(field, op, value); }
    public QueryBuilder<T> orWhere(String field, Object value) { return or().where(field, value); }
    public QueryBuilder<T> orWhere(String field, String op, Object value){ return or().where(field, op, value); }
    public QueryBuilder<T> whereLike(String field, String pattern){ return where(field, " LIKE ", pattern); }
    public QueryBuilder<T> whereNotLike(String field, String pattern) { return where(field, " NOT LIKE ", pattern); }
    public QueryBuilder<T> whereIn(String field, Collection<?> values) { return where(field, " IN ", values); }
    public QueryBuilder<T> whereNotIn(String field, Collection<?> values) { return where(field, " NOT IN ", values); }
    public QueryBuilder<T> andWhereNull(String field) { return andWhereIsNull(field); }
    public QueryBuilder<T> orWhereNull(String field) { return orWhereIsNull(field); }
    public QueryBuilder<T> andWhereNotNull(String field) { return andWhereIsNotNull(field); }
    public QueryBuilder<T> orWhereNotNull(String field) { return orWhereIsNotNull(field); }
    public QueryBuilder<T> andWhereFunction(String function, String field, String operator, Object value) { return and().whereFunction(function, field, operator, value); }
    public QueryBuilder<T> andWhereIsNull(String field) { return and().whereIsNull(field); }
    public QueryBuilder<T> orWhereIsNull(String field) {return or().whereIsNull(field);}
    public QueryBuilder<T> andWhereIsNotNull(String field) { return and().whereIsNotNull(field);}
    public QueryBuilder<T> orWhereIsNotNull(String field) { return or().whereIsNotNull(field); }
    public QueryBuilder<T> andWhereIn(String field, Collection<?> values) {
        return and().whereIn(field, values);
    }
    public QueryBuilder<T> orWhereIn(String field, Collection<?> values) {
        return or().whereIn(field, values);
    }
    public QueryBuilder<T> andWhereNotIn(String field, Collection<?> values) {
        return and().whereNotIn(field, values);
    }
    public QueryBuilder<T> orWhereNotIn(String field, Collection<?> values) {
        return or().whereNotIn(field, values);
    }
    public QueryBuilder<T> andWhereLike(String field, String pattern) {
        return and().whereLike(field, pattern);
    }
    public QueryBuilder<T> orWhereLike(String field, String pattern) {
        return or().whereLike(field, pattern);
    }
    public QueryBuilder<T> andWhereNotLike(String field, String pattern) {
        return and().whereNotLike(field, pattern);
    }
    public QueryBuilder<T> orWhereNotLike(String field, String pattern) {
        return or().whereNotLike(field, pattern);
    }
    /** {@code LOWER(field) LIKE %pattern%} (the pattern is trimmed and lowercased); the first condition of a group. */
    public QueryBuilder<T> whereLikeIgnoreCase(String field, String pattern) {
        return whereFunction("LOWER", field, " LIKE ", "%" + pattern.toLowerCase().trim() + "%");
    }
    public QueryBuilder<T> andWhereLikeIgnoreCase(String field, String pattern) {
        return and().whereFunction("LOWER", field, " LIKE ", "%" + pattern.toLowerCase().trim() + "%");
    }
    public QueryBuilder<T> orWhereLikeIgnoreCase(String field, String pattern) {
        return or().whereFunction("LOWER", field, " LIKE ", "%" + pattern.toLowerCase().trim() + "%");
    }
    public QueryBuilder<T> orWhereFunction(String function, String field, String operator, Object value) {
        return or().whereFunction(function, field, operator, value);
    }
    public QueryBuilder<T> andWhereFunction(String function, String field, Object value) {
        return and().whereFunction(function, field, " = ", value);
    }
    public QueryBuilder<T> orWhereFunction(String function, String field, Object value) {
        return or().whereFunction(function, field, " = ", value);
    }
    public QueryBuilder<T> whereIgnoreCase(String field, String value) {
        if (value == null) return whereIsNull(field);
        return whereFunction("LOWER", field, "=", value.toLowerCase());
    }
    public QueryBuilder<T> andWhereIgnoreCase(String field, String value) {
        return and().whereIgnoreCase(field, value);
    }
    public QueryBuilder<T> orWhereIgnoreCase(String field, String value) {
        return or().whereIgnoreCase(field, value);
    }
    public QueryBuilder<T> whereTrim(String field, String value) {
        if (value == null) return whereIsNull(field);
        return whereFunction("TRIM", field, "=", value.trim());
    }
    public QueryBuilder<T> andWhereTrim(String field, String value) {
        return and().whereTrim(field, value);
    }
    public QueryBuilder<T> whereTrimIgnoreCase(String field, String value) {
        if (value == null) return whereIsNull(field);
        // renders LOWER(TRIM(e.field)) = :param: the function wraps the field once, the operator closes the second call
        return whereFunction("LOWER(TRIM", field, ") = ", value.trim().toLowerCase());
    }
    public QueryBuilder<T> andWhereTrimIgnoreCase(String field, String value) {
        return and().whereTrimIgnoreCase(field, value);
    }
    public QueryBuilder<T> orWhereTrimIgnoreCase(String field, String value) {
        return or().whereTrimIgnoreCase(field, value);
    }
    public QueryBuilder<T> where(String field, Object value) {
        return where(field, " = ", value);
    }
    public QueryBuilder<T> andWhereBetween(String field, Object start, Object end) {
        return and().whereBetween(field, start, end);
    }
    public QueryBuilder<T> orWhereBetween(String field, Object start, Object end) {
        return or().whereBetween(field, start, end);
    }
    public QueryBuilder<T> andWhereBetweenInclusiveStart(String field, Object start, Object endExclusive) {
        return and().where(field, ">=", start)
                .andWhere(field, "<", endExclusive);
    }
    /** {@code field} (a timestamp) falls on the calendar days from {@code firstDay} to {@code lastDay}, both included. */
    public QueryBuilder<T> andWhereOnDays(String field, java.time.Instant firstDay, java.time.Instant lastDay) {
        java.time.OffsetDateTime start = com.pointregister.utils.AppTime.startOf(com.pointregister.utils.AppTime.day(firstDay)).atOffset(java.time.ZoneOffset.UTC);
        java.time.OffsetDateTime end = com.pointregister.utils.AppTime.startOf(com.pointregister.utils.AppTime.day(lastDay).plusDays(1)).atOffset(java.time.ZoneOffset.UTC);
        return andWhereBetweenInclusiveStart(field, start, end);
    }
    public QueryBuilder<T> whereBetween(String field, Object start, Object end) {
        if (start == null || end == null) {
            throw new IllegalArgumentException("BETWEEN requires non-null start and end values");
        }

        String logicalOp = determineLogicalOperator();

        String paramStart = "param" + paramCounter++;
        conditions.add(new FieldCondition(null, field, " >= ", paramStart, start, logicalOp, currentNot));

        String paramEnd = "param" + paramCounter++;
        conditions.add(new FieldCondition(null, field, " <= ", paramEnd, end, "AND", false));

        resetPendingState();
        return this;
    }
    public QueryBuilder<T> where(String field, String operator, Object value) {
        String logicalOp = determineLogicalOperator();
        String paramName = "param" + paramCounter++;

        conditions.add(new FieldCondition(
                null, field, operator, paramName, value, logicalOp, currentNot
        ));

        resetPendingState();
        return this;
    }
    public QueryBuilder<T> whereFunction(String function, String field, String operator, Object value) {
        String logicalOp = determineLogicalOperator();
        String paramName = "param" + paramCounter++;

        conditions.add(new FieldCondition(
                function, field, operator, paramName, value, logicalOp, currentNot
        ));

        resetPendingState();
        return this;
    }

    /**
     * A hand-written JPQL condition, e.g. {@code "lower(coalesce(e.tags, '')) LIKE :q"}; bind its parameters with
     * {@link #param}. Use the builder's alias ({@code e} unless {@link #withAlias} changed it).
     */
    public QueryBuilder<T> whereRaw(String jpqlCondition) {
        if (jpqlCondition == null || jpqlCondition.isBlank()) throw new IllegalArgumentException("Condition cannot be blank");
        String logicalOp = determineLogicalOperator();
        conditions.add(FieldCondition.raw(jpqlCondition, logicalOp, currentNot));
        resetPendingState();
        return this;
    }
    public QueryBuilder<T> andWhereRaw(String jpqlCondition) { return and().whereRaw(jpqlCondition); }
    public QueryBuilder<T> orWhereRaw(String jpqlCondition) { return or().whereRaw(jpqlCondition); }

    public int delete() {
        this.deleteMode = true;
        return done();
    }

    private int done() {
        if (conditions.isEmpty()) {
            throw new IllegalStateException("Refusing to delete without conditions");
        }
        Query query = buildDeleteQuery();
        setParameters(query);
        return query.executeUpdate();
    }

    /**
     * Deletes every row matching the accumulated where-conditions.
     * Previously this ignored the conditions and wiped the whole table for all tenants.
     */
    public int deleteAll() {
        return delete();
    }

    public QueryBuilder<T> withAlias(String alias) { this.mainAlias = alias; return this; }
    /** The root entity's alias in JPQL ({@code e} unless {@link #withAlias} changed it), for {@link #whereRaw}. */
    public String alias() { return mainAlias; }
    public QueryBuilder<T> join(String field, String alias) { return join(field, alias, "INNER"); }
    public QueryBuilder<T> join(String field, String alias, String type){ joins.add(new JoinCondition(field, alias, type.toUpperCase())); return this; }
    /** Replaces any earlier ordering; add tie-breakers with {@link #thenByAsc}/{@link #thenByDesc}. */
    public QueryBuilder<T> orderByAsc(String field) { orderByClauses.clear(); return thenByAsc(field); }
    public QueryBuilder<T> orderByDesc(String field) { orderByClauses.clear(); return thenByDesc(field); }
    public QueryBuilder<T> thenByAsc(String field) { orderByClauses.add(qualify(field) + " ASC"); return this; }
    public QueryBuilder<T> thenByDesc(String field) { orderByClauses.add(qualify(field) + " DESC"); return this; }
    public boolean hasOrderBy() { return !orderByClauses.isEmpty(); }
    /**
     * Replaces the ordering with a hand-written JPQL ORDER BY list, e.g. {@code "e.sortAt ASC NULLS LAST, e.id"}, for
     * what orderBy/thenBy can't express (NULLS LAST, expressions). Never pass user input here.
     */
    public QueryBuilder<T> orderByRaw(String jpqlOrderBy) {
        if (jpqlOrderBy == null || jpqlOrderBy.isBlank()) throw new IllegalArgumentException("Order by cannot be blank");
        orderByClauses.clear();
        orderByClauses.add(jpqlOrderBy.trim());
        return this;
    }
    public QueryBuilder<T> setFirstResult(int value) { this.firstResult = value >= 0 ? value : null; return this; }
    public QueryBuilder<T> setMaxResults(int value) { this.maxResults = value > 0 ? value : null; return this; }
    public QueryBuilder<T> limit(int maxResults) { return setMaxResults(maxResults); }
    public QueryBuilder<T> limit(int offset, int maxResults) { setFirstResult(offset);setMaxResults(maxResults); return this;}
    public QueryBuilder<T> offset(int value) { return setFirstResult(value);}
    public QueryBuilder<T> nativeQuery(String sql) { this.nativeSqlQuery = sql; return this; }

    /**
     * The query's flush mode. {@code FlushModeType.COMMIT} stops the query from first flushing the caller's pending
     * entity changes (Hibernate flushes the whole session before a native query by default), e.g. for a hot-path
     * read of a table no entity maps.
     */
    public QueryBuilder<T> flushMode(FlushModeType mode) { this.flushMode = mode; return this; }

    /**
     * Locks the rows {@link #list} or {@link #execute} return ({@code SELECT ... FOR UPDATE}) until the transaction
     * ends, so two requests changing the same row (a stock count, say) can't lose an update. JPQL queries only.
     */
    public QueryBuilder<T> forUpdate() { this.lockMode = LockModeType.PESSIMISTIC_WRITE; return this; }
    public QueryBuilder<T> groupBy(String... fields) {
        if (fields == null || fields.length == 0) {
            throw new IllegalArgumentException("groupBy requires at least one field");
        }
        for (String field : fields) {
            if (field != null && !field.isBlank()) {
                groupByFields.add(field.trim());
            }
        }
        return this;
    }

    public QueryBuilder<T> having(String field, Object value) {
        return having(field, " = ", value);
    }

    public QueryBuilder<T> having(String field, String operator, Object value) {
        String logicalOp = determineHavingLogicalOperator();
        String paramName = "param" + paramCounter++;

        havingConditions.add(new FieldCondition(null, field, operator, paramName, value, logicalOp, false));
        pendingHavingLogicalOperator = null;
        return this;
    }

    public QueryBuilder<T> havingFunction(String function, String field, String operator, Object value) {
        String logicalOp = determineHavingLogicalOperator();
        String paramName = "param" + paramCounter++;

        havingConditions.add(new FieldCondition(function, field, operator, paramName, value, logicalOp, false));
        pendingHavingLogicalOperator = null;
        return this;
    }

    public QueryBuilder<T> havingIsNull(String field) {
        String logicalOp = determineHavingLogicalOperator();
        havingConditions.add(new FieldCondition(null, field, " IS NULL", null, null, logicalOp, false));
        pendingHavingLogicalOperator = null;
        return this;
    }

    public QueryBuilder<T> havingIsNotNull(String field) {
        String logicalOp = determineHavingLogicalOperator();
        havingConditions.add(new FieldCondition(null, field, " IS NOT NULL", null, null, logicalOp, false));
        pendingHavingLogicalOperator = null;
        return this;
    }

    public QueryBuilder<T> andHaving(String field, Object value) {
        pendingHavingLogicalOperator = "AND";
        return having(field, value);
    }

    public QueryBuilder<T> andHaving(String field, String operator, Object value) {
        pendingHavingLogicalOperator = "AND";
        return having(field, operator, value);
    }

    public QueryBuilder<T> orHaving(String field, Object value) {
        pendingHavingLogicalOperator = "OR";
        return having(field, value);
    }

    public QueryBuilder<T> orHaving(String field, String operator, Object value) {
        pendingHavingLogicalOperator = "OR";
        return having(field, operator, value);
    }

    public QueryBuilder<T> andHavingFunction(String function, String field, String operator, Object value) {
        pendingHavingLogicalOperator = "AND";
        return havingFunction(function, field, operator, value);
    }

    public QueryBuilder<T> orHavingFunction(String function, String field, String operator, Object value) {
        pendingHavingLogicalOperator = "OR";
        return havingFunction(function, field, operator, value);
    }

    public QueryBuilder<T> andHavingIsNull(String field) {
        pendingHavingLogicalOperator = "AND";
        return havingIsNull(field);
    }

    public QueryBuilder<T> orHavingIsNull(String field) {
        pendingHavingLogicalOperator = "OR";
        return havingIsNull(field);
    }

    public QueryBuilder<T> andHavingIsNotNull(String field) {
        pendingHavingLogicalOperator = "AND";
        return havingIsNotNull(field);
    }

    public QueryBuilder<T> orHavingIsNotNull(String field) {
        pendingHavingLogicalOperator = "OR";
        return havingIsNotNull(field);
    }

    public QueryBuilder<T> nativeSql(String sql) {
        this.nativeSqlQuery = sql;
        return this;
    }

    public QueryBuilder<T> param(String name, Object value) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Parameter name cannot be null or blank");
        }
        String cleanName = name.startsWith(":") ? name.substring(1) : name;
        extraParams.put(cleanName, value);
        sharedParams.remove(cleanName);
        return this;
    }

    /**
     * Binds a shared parameter set: entries the query doesn't use are ignored (as with NamedParameterJdbcTemplate),
     * so one map can serve several queries. Parameters bound with {@link #param} must all be used.
     */
    public QueryBuilder<T> params(Map<String, Object> parameters) {
        if (parameters != null) {
            parameters.forEach((name, value) -> {
                param(name, value);
                sharedParams.add(name.startsWith(":") ? name.substring(1) : name);
            });
        }
        return this;
    }

    public QueryBuilder<T> clearParams() {
        extraParams.clear();
        sharedParams.clear();
        return this;
    }

    // these are mainly for native SQL parameter binding.
    public QueryBuilder<T> paramIn(String name, Collection<?> values) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Parameter name cannot be null or blank");
        }
        if (values == null) {
            throw new IllegalArgumentException("Collection for IN clause cannot be null");
        }
        String cleanName = name.startsWith(":") ? name.substring(1) : name;

        // Empty collections are dangerous in SQL (IN () is invalid)
        if (values.isEmpty()) {
            // Bind a value that will never match instead of generating invalid SQL
            extraParams.put(cleanName, List.of("__EMPTY_IN_CLAUSE__"));
        } else {
            extraParams.put(cleanName, values);
        }
        return this;
    }

    public QueryBuilder<T> paramIn(String name, Object... values) {
        if (values == null || values.length == 0) {
            return paramIn(name, List.of());
        }
        return paramIn(name, Arrays.asList(values));
    }

    public QueryBuilder<T> paramNotIn(String name, Collection<?> values) {
        return paramIn(name, values);
    }

    public QueryBuilder<T> paramNotIn(String name, Object... values) {
        return paramIn(name, values);
    }

    /**
     * The matching rows. For native SQL they are: entities when the builder's class is an {@code @Entity} (select all
     * its columns), {@link Row}s for {@link #sql}, otherwise what JPA returns (a scalar or an {@code Object[]} per row).
     */
    @SuppressWarnings("unchecked")
    public List<T> list() {
        if (deleteMode) throw new IllegalStateException("Cannot call .list() in delete mode");
        if (clazz == Row.class) return (List<T>) rows();
        Query query = nativeSqlQuery != null ? buildNativeQuery() : buildQuery();
        applyPagination(query);
        applyLock(query);
        return query.getResultList();
    }

    @SuppressWarnings("unchecked")
    public T execute() {
        if (deleteMode) throw new IllegalStateException("Cannot call .execute() in delete mode");
        if (clazz == Row.class) return (T) rows().stream().findFirst().orElse(null);
        Query query = nativeSqlQuery != null ? buildNativeQuery() : buildQuery();
        applyPagination(query);
        applyLock(query);
        List<?> result = query.getResultList();
        return result.isEmpty() ? null : (T) result.getFirst();
    }

    /** Native SQL rows (or JPQL {@link #select} columns) read by label; see {@link Row}. */
    @SuppressWarnings("unchecked")
    public List<Row> rows() {
        if (deleteMode) throw new IllegalStateException("Cannot read rows in delete mode");
        if (nativeSqlQuery != null) {
            // read every column by position with its own label: a Tuple keeps one column per label, so two columns
            // of the same name (a.name and b.name, or unaliased expressions, all "?column?") would collapse into one
            Query query = entityManager.createNativeQuery(nativeSqlQuery);
            setParameters(query);
            applyPagination(query);
            query.unwrap(org.hibernate.query.NativeQuery.class).setTupleTransformer((tuple, aliases) -> {
                String[] labels = new String[tuple.length];
                for (int i = 0; i < labels.length; i++) labels[i] = aliases != null && i < aliases.length && aliases[i] != null ? aliases[i] : "c" + i;
                return new Row(labels, tuple);
            });
            return (List<Row>) query.getResultList();
        }
        Query query = buildTupleQuery();
        applyPagination(query);
        List<Tuple> tuples = query.getResultList();
        List<Row> out = new ArrayList<>(tuples.size());
        for (Tuple t : tuples) out.add(toRow(t));
        return out;
    }

    /** Every row mapped with {@code mapper}, e.g. {@code .list(r -> new View(r.getString("id"), r.longValue("n")))}. */
    public <R> List<R> list(Function<Row, R> mapper) {
        return rows().stream().map(mapper).toList();
    }

    /**
     * The first row mapped with {@code mapper}, if any. Also reads the row of a native
     * {@code UPDATE/INSERT/DELETE ... RETURNING}.
     */
    public <R> Optional<R> first(Function<Row, R> mapper) {
        Integer max = maxResults;
        if (max == null && mayAddLimit()) maxResults = 1;
        try {
            return rows().stream().findFirst().map(mapper);
        } finally {
            maxResults = max;
        }
    }

    /**
     * The first column of the first row, converted to {@code type} (null when there is no row or it is NULL). Also
     * reads the value of a native {@code UPDATE/INSERT/DELETE ... RETURNING}.
     */
    public <R> R scalar(Class<R> type) {
        if (deleteMode) throw new IllegalStateException("Cannot call .scalar() in delete mode");
        Query query = nativeSqlQuery != null ? entityManager.createNativeQuery(nativeSqlQuery) : buildQuery();
        if (nativeSqlQuery != null) setParameters(query);
        applyPagination(query);
        if (maxResults == null && mayAddLimit()) query.setMaxResults(1);
        List<?> result = query.getResultList();
        Object value = result.isEmpty() ? null : result.getFirst();   // not stream().findFirst(): the value may be NULL
        if (value instanceof Object[] cols) value = cols.length == 0 ? null : cols[0];
        return convert(value, type);
    }

    /** Runs native {@code INSERT}/{@code UPDATE}/{@code DELETE} SQL; returns the affected row count. Needs a transaction. */
    public int update() {
        if (nativeSqlQuery == null) throw new IllegalStateException(".update() runs native SQL; call nativeQuery(sql) first");
        Query query = entityManager.createNativeQuery(nativeSqlQuery);
        setParameters(query);
        return query.executeUpdate();
    }

    /**
     * Runs one native {@code INSERT}/{@code UPDATE}/{@code DELETE} with positional {@code ?} parameters once per row,
     * as JDBC batches on the caller's transaction (for seeding thousands of rows; one round trip per batch instead of
     * per row). Pending entity changes are flushed first. Returns the total affected row count. Needs a transaction.
     */
    public int batchUpdate(Collection<Object[]> rows) {
        if (nativeSqlQuery == null) throw new IllegalStateException(".batchUpdate() runs native SQL; call nativeQuery(sql) first");
        if (rows == null || rows.isEmpty()) return 0;
        if (!entityManager.isJoinedToTransaction()) throw new TransactionRequiredException(".batchUpdate() needs a transaction");
        entityManager.flush();
        return entityManager.unwrap(Session.class).doReturningWork(con -> {
            int total = 0, pending = 0;
            try (PreparedStatement ps = con.prepareStatement(nativeSqlQuery)) {
                for (Object[] row : rows) {
                    for (int i = 0; i < row.length; i++) ps.setObject(i + 1, row[i]);
                    ps.addBatch();
                    if (++pending == BATCH_SIZE) {
                        total += sum(ps.executeBatch());
                        pending = 0;
                    }
                }
                if (pending > 0) total += sum(ps.executeBatch());
            }
            return total;
        });
    }

    private static final int BATCH_SIZE = 500;

    private static int sum(int[] counts) {
        int n = 0;
        for (int c : counts) n += Math.max(0, c);   // SUCCESS_NO_INFO (-2) counts as nothing known
        return n;
    }

    public long count() {
        if (deleteMode) throw new IllegalStateException("Cannot call .count() in delete mode");
        Query query = nativeSqlQuery != null ? buildNativeCountQuery() : buildCountQuery();
        return ((Number) query.getSingleResult()).longValue();
    }

    @SuppressWarnings("unchecked")
    static <R> R convert(Object value, Class<R> type) {
        if (value == null) return null;
        if (type.isInstance(value)) return (R) value;
        if (type == Long.class) return (R) Row.toLong(value);
        if (type == Integer.class) return (R) Row.toInt(value);
        if (type == Double.class) return (R) Row.toDouble(value);
        if (type == java.math.BigDecimal.class) return (R) Row.toBigDecimal(value);
        if (type == Boolean.class) return (R) Row.toBoolean(value);
        if (type == String.class) return (R) Row.toStr(value);
        if (type == java.time.OffsetDateTime.class) return (R) Row.toOffsetDateTime(value);
        if (type == java.time.Instant.class) return (R) Row.toInstant(value);
        if (type == java.time.LocalDate.class) return (R) Row.toLocalDate(value);
        return type.cast(value);
    }

    private static Row toRow(Tuple t) {
        List<TupleElement<?>> elements = t.getElements();
        String[] labels = new String[elements.size()];
        Object[] values = new Object[elements.size()];
        for (int i = 0; i < labels.length; i++) {
            String alias = elements.get(i).getAlias();
            labels[i] = alias == null ? "c" + i : alias;
            values[i] = t.get(i);
        }
        return new Row(labels, values);
    }

    public QueryBuilder<T> printQry() {
        if (nativeSqlQuery != null) {
            System.out.println("=== NATIVE SQL ===");
            System.out.println(nativeSqlQuery);
        } else {
            String type = deleteMode ? "DELETE" : "SELECT";
            StringBuilder jpql = new StringBuilder();

            if (deleteMode) {
                jpql.append("DELETE FROM ");
            } else {
                jpql.append("SELECT ");
                if (selectDistinct) jpql.append("DISTINCT ");

                if (!selectItems.isEmpty()) {
                    for (int i = 0; i < selectItems.size(); i++) {
                        if (i > 0) jpql.append(", ");
                        SelectItem item = selectItems.get(i);
                        jpql.append(item.expression);
                        if (item.alias != null && !item.alias.isBlank()) {
                            jpql.append(" AS ").append(item.alias);
                        }
                    }
                } else {
                    jpql.append(mainAlias);
                }
                jpql.append(" FROM ");
            }

            jpql.append(entityName()).append(" ").append(mainAlias);
            if (!deleteMode) {
                appendJoins(jpql);
            }
            appendWhereClause(jpql);

            if (!deleteMode) {
                appendGroupBy(jpql);
                appendHavingClause(jpql);
            }

            if (!deleteMode) {
                appendOrderBy(jpql);
            }

            System.out.println("=== JPQL " + type + " ===");
            System.out.println(jpql);
        }

        // Parameters (from both WHERE and HAVING + any .param() calls)
        System.out.println("=== PARAMETERS ===");
        boolean hasParams = false;

        for (FieldCondition c : conditions) {
            if (c.getParamName() != null) {
                System.out.println("  :" + c.getParamName() + " = " + c.getFieldValue());
                hasParams = true;
            }
        }
        for (FieldCondition c : havingConditions) {
            if (c.getParamName() != null) {
                System.out.println("  :" + c.getParamName() + " = " + c.getFieldValue());
                hasParams = true;
            }
        }

        for (Map.Entry<String, Object> entry : extraParams.entrySet()) {
            System.out.println("  :" + entry.getKey() + " = " + entry.getValue());
            hasParams = true;
        }

        if (!hasParams) {
            System.out.println("  (none)");
        }
        System.out.println("===================");

        return this;
    }

    private Query buildQuery() {
        StringBuilder jpql = new StringBuilder();
        jpql.append("SELECT ");
        if (selectDistinct) jpql.append("DISTINCT ");

        if (!selectItems.isEmpty()) {
            for (int i = 0; i < selectItems.size(); i++) {
                if (i > 0) jpql.append(", ");
                SelectItem item = selectItems.get(i);
                jpql.append(item.expression);
                if (item.alias != null && !item.alias.isBlank()) {
                    jpql.append(" AS ").append(item.alias);
                }
            }
        } else {
            jpql.append(mainAlias);
        }

        jpql.append(" FROM ").append(entityName()).append(" ").append(mainAlias);
        appendJoins(jpql);
        appendWhereClause(jpql);
        appendGroupBy(jpql);
        appendHavingClause(jpql);
        appendOrderBy(jpql);

        Query query = selectItems.isEmpty()
                ? entityManager.createQuery(jpql.toString(), clazz)
                : entityManager.createQuery(jpql.toString());

        setParameters(query);
        return query;
    }

    private Query buildCountQuery() {
        StringBuilder jpql = new StringBuilder("SELECT COUNT(").append(mainAlias)
                .append(") FROM ").append(entityName()).append(" ").append(mainAlias);
        appendJoins(jpql);
        appendWhereClause(jpql);
        Query query = entityManager.createQuery(jpql.toString());
        setParameters(query);
        return query;
    }

    private Query buildDeleteQuery() {
        StringBuilder jpql = new StringBuilder("DELETE FROM ")
                .append(entityName()).append(" ").append(mainAlias);
        StringBuilder where = new StringBuilder();
        appendWhereClause(where);
        if (where.isEmpty()) throw new IllegalStateException("DELETE must have WHERE clause");
        jpql.append(where);
        return entityManager.createQuery(jpql.toString());
    }

    private Query buildNativeQuery() {
        Query query = clazz.isAnnotationPresent(Entity.class)
                ? entityManager.createNativeQuery(nativeSqlQuery, clazz)
                : entityManager.createNativeQuery(nativeSqlQuery);
        setParameters(query);
        return query;
    }

    private Query buildTupleQuery() {
        if (selectItems.isEmpty()) throw new IllegalStateException("rows() on a JPQL query needs select(...) columns");
        StringBuilder jpql = new StringBuilder("SELECT ");
        if (selectDistinct) jpql.append("DISTINCT ");
        for (int i = 0; i < selectItems.size(); i++) {
            if (i > 0) jpql.append(", ");
            SelectItem item = selectItems.get(i);
            jpql.append(item.expression);
            if (item.alias != null && !item.alias.isBlank()) jpql.append(" AS ").append(item.alias);
        }
        jpql.append(" FROM ").append(entityName()).append(" ").append(mainAlias);
        appendJoins(jpql);
        appendWhereClause(jpql);
        appendGroupBy(jpql);
        appendHavingClause(jpql);
        appendOrderBy(jpql);
        Query query = entityManager.createQuery(jpql.toString(), Tuple.class);
        setParameters(query);
        return query;
    }

    private Query buildNativeCountQuery() {
        String sql = "SELECT COUNT(*) FROM (" + nativeSqlQuery + ") tmp";
        Query query = entityManager.createNativeQuery(sql);
        setParameters(query);
        return query;
    }

    private void appendJoins(StringBuilder sb) {
        joins.forEach(j -> sb.append(" ")
                .append(j.joinType()).append(" JOIN ")
                .append(mainAlias).append(".").append(j.fieldName())
                .append(" ").append(j.alias()));
    }

    private void appendWhereClause(StringBuilder sb) {
        if (conditions.isEmpty()) return;
        sb.append(" WHERE ");
        boolean expectOp = false;

        for (FieldCondition c : conditions) {
            if (c.isGroupStart()) {
                if (expectOp) sb.append(" ").append(c.getLogicalOperator() != null ? c.getLogicalOperator() : "AND").append(" ");
                if (c.isGroupNegated()) sb.append("NOT ");
                sb.append("(");
                expectOp = false;
                continue;
            }
            if (c.isGroupEnd()) {
                sb.append(")");
                expectOp = true;
                continue;
            }

            if (expectOp) {
                String op = c.getLogicalOperator() != null ? c.getLogicalOperator() : "AND";
                sb.append(" ").append(op).append(" ");
            }

            String condition = getCondition(c);

            sb.append(condition);
            expectOp = true;
        }
    }

    @NotNull
    private String getCondition(FieldCondition c) {
        if (c.isRaw()) {
            return (c.isNegated() ? "NOT (" : "(") + c.getFieldName() + ")";
        }
        String expr = qualify(c.getFieldName());
        if (c.getFunction() != null) {
            expr = c.getFunction().toUpperCase() + "(" + expr + ")";
        }

        String operator = c.getComparisonOperator();
        String condition;

        if (c.getParamName() == null) {
            condition = expr + operator;
        } else {
            String paramRef = ":" + c.getParamName();
            if (c.isInClause()) {
                paramRef = "(" + paramRef + ")";
            }
            condition = expr + operator + paramRef;
        }

        if (c.isNegated()
                && !" IN ".equalsIgnoreCase(operator)
                && !" NOT IN ".equalsIgnoreCase(operator)
                && !" IS NULL".equalsIgnoreCase(operator.trim())
                && !" IS NOT NULL".equalsIgnoreCase(operator.trim())) {
            condition = "NOT (" + condition + ")";
        }
        return condition;
    }

    private void appendOrderBy(StringBuilder sb) {
        if (!orderByClauses.isEmpty()) {
            sb.append(" ORDER BY ").append(String.join(", ", orderByClauses));
        }
    }
    private void appendGroupBy(StringBuilder sb) {
        if (groupByFields.isEmpty()) return;
        sb.append(" GROUP BY ");
        for (int i = 0; i < groupByFields.size(); i++) {
            if (i > 0) sb.append(", ");
            String field = groupByFields.get(i);
            if (field.contains(".") || field.contains("(")) {
                sb.append(field);
            } else {
                sb.append(mainAlias).append(".").append(field);
            }
        }
    }

    private void appendHavingClause(StringBuilder sb) {
        if (havingConditions.isEmpty()) return;
        sb.append(" HAVING ");
        boolean expectOp = false;

        for (FieldCondition c : havingConditions) {
            if (expectOp) {
                String op = c.getLogicalOperator() != null ? c.getLogicalOperator() : "AND";
                sb.append(" ").append(op).append(" ");
            }
            sb.append(getCondition(c));
            expectOp = true;
        }
    }

    private void applyLock(Query query) {
        if (lockMode == null) return;
        if (nativeSqlQuery != null) throw new IllegalStateException("forUpdate() is for JPQL queries; write FOR UPDATE in native SQL");
        query.setLockMode(lockMode);
    }

    private void setParameters(Query query) {
        // every query this builder runs is bound here, so the flush mode is applied here too
        if (flushMode != null) query.setFlushMode(flushMode);
        for (FieldCondition c : conditions) {
            if (c.getParamName() != null) {
                query.setParameter(c.getParamName(), c.getFieldValue());
            }
        }
        for (FieldCondition c : havingConditions) {
            if (c.getParamName() != null) {
                query.setParameter(c.getParamName(), c.getFieldValue());
            }
        }

        Set<String> declared = sharedParams.isEmpty() ? null : declaredParameterNames(query);
        for (Map.Entry<String, Object> entry : extraParams.entrySet()) {
            if (declared != null && sharedParams.contains(entry.getKey()) && !declared.contains(entry.getKey())) continue;
            if (entry.getValue() == null && nativeSqlQuery != null) {
                bindUntypedNull(query, entry.getKey());
            } else {
                query.setParameter(entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * A null with no Java type: Hibernate would bind it as {@code setNull(i, Types.VARBINARY)}, which Postgres reads
     * as bytea and rejects for timestamptz, integer, boolean, numeric... columns. This binds {@code setNull(i, Types.NULL)}
     * instead (as JdbcTemplate did), so the server types it from the column or expression. A bare {@code :x IS NULL}
     * then has no type to infer: write {@code CAST(:x AS text) IS NULL}.
     */
    private static void bindUntypedNull(Query query, String name) {
        query.unwrap(org.hibernate.query.NativeQuery.class).setParameter(name, null, UNTYPED_NULL);
    }

    private static final org.hibernate.type.JavaObjectType UNTYPED_NULL = new org.hibernate.type.JavaObjectType(
            org.hibernate.type.descriptor.jdbc.ObjectNullAsNullTypeJdbcType.INSTANCE,
            org.hibernate.type.descriptor.java.ObjectJavaType.INSTANCE);

    private static Set<String> declaredParameterNames(Query query) {
        Set<String> names = new HashSet<>();
        for (jakarta.persistence.Parameter<?> p : query.getParameters()) {
            if (p.getName() != null) names.add(p.getName());
        }
        return names;
    }

    /**
     * Whether first()/scalar() may cap the query at one row. Not for native DML, nor for native SQL whose own row
     * limit or lock Hibernate's {@code fetch first ? rows only} would clash with:
     * <ul>
     *   <li>SQL ending in its own LIMIT / FETCH FIRST, with or without a locking clause after it;</li>
     *   <li>SQL ending in FOR SHARE / FOR NO KEY UPDATE / FOR KEY SHARE (Hibernate appends the cap after those).</li>
     * </ul>
     * A bare {@code ... FOR UPDATE [SKIP LOCKED]} keeps the cap: Hibernate inserts it before the FOR UPDATE, so a
     * claim-one query still locks one row, not the whole result.
     */
    private boolean mayAddLimit() {
        return !isNativeDml() && !(nativeSqlQuery != null && OWN_LIMIT_OR_LOCK.matcher(stripTail(nativeSqlQuery)).find());
    }

    private static final String OWN_LIMIT = "(\\blimit\\s+[^\\s()]+(\\s+offset\\s+[^\\s()]+(\\s+rows?)?)?"
            + "|\\bfetch\\s+(first|next)\\b[^()]*\\bonly)";
    private static final java.util.regex.Pattern OWN_LIMIT_OR_LOCK = java.util.regex.Pattern.compile(
            "(?is)(" + OWN_LIMIT + "(\\s+for\\s+(no\\s+key\\s+update|update|key\\s+share|share)\\b[^()]*)?"
                    + "|\\bfor\\s+(no\\s+key\\s+update|key\\s+share|share)\\b[^()]*)$");

    /** The SQL without trailing whitespace and semicolons. */
    private static String stripTail(String sql) {
        int end = sql.length();
        while (end > 0 && (Character.isWhitespace(sql.charAt(end - 1)) || sql.charAt(end - 1) == ';')) end--;
        return sql.substring(0, end);
    }

    /** Native INSERT/UPDATE/DELETE (e.g. with RETURNING): Postgres rejects a LIMIT appended to these. */
    private boolean isNativeDml() {
        if (nativeSqlQuery == null) return false;
        String head = nativeSqlQuery.stripLeading().toLowerCase(Locale.ROOT);
        return head.startsWith("update") || head.startsWith("insert") || head.startsWith("delete");
    }

    private void applyPagination(Query query) {
        if (firstResult != null) query.setFirstResult(firstResult);
        if (maxResults != null) query.setMaxResults(maxResults);
    }

    private String determineLogicalOperator() {
        // the first condition (of the query or of a group) has nothing to join; after a group's end() it does
        if (conditions.isEmpty() || conditions.getLast().isGroupStart()) return null;
        return pendingLogicalOperator != null ? pendingLogicalOperator : "AND";
    }

    private String determineHavingLogicalOperator() {
        if (havingConditions.isEmpty()) return null;
        return pendingHavingLogicalOperator != null ? pendingHavingLogicalOperator : "AND";
    }

    private String qualify(String field) {
        if (field == null) return null;
        field = field.trim();
        if (field.contains("(") || field.contains(" ")) {
            return field;
        }
        if (field.contains(".") && isAliasPath(field)) {
            return field;
        }
        // a plain field, or a path on the root such as "user.id" (the entities' _userId constants)
        return mainAlias + "." + field;
    }

    /** True when the path starts with the root alias or a join alias, e.g. {@code e.name} or {@code o.id}. */
    private boolean isAliasPath(String path) {
        String head = path.substring(0, path.indexOf('.'));
        if (head.equals(mainAlias)) return true;
        for (JoinCondition j : joins) {
            if (head.equals(j.alias())) return true;
        }
        return false;
    }

    private String normalizeSelectExpression(String expr) {
        if (expr.contains("(") || expr.contains(".")) {
            return expr;
        }
        return mainAlias + "." + expr;
    }
    /** The JPQL entity name: {@code @Entity(name = ...)} when set, otherwise the class's simple name. */
    private String entityName() {
        Entity entity = clazz.getAnnotation(Entity.class);
        return entity != null && !entity.name().isBlank() ? entity.name() : clazz.getSimpleName();
    }

    private void resetPendingState() {
        pendingLogicalOperator = null;
        currentNot = false;
    }
}