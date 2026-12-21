/*
 * Edelweiss SQLite 扩展：
 *   - ed_configure(mappings, allow_search_chat, chat_id) 安装 Authorizer
 *   - search_chat(keyword) 表值函数：全文检索当前群消息
 *
 * 业务 SQL、编码和脱敏都在 Kotlin 侧；这里只提供底层连接能力。
 */
#include "sqlite3ext.h"
SQLITE_EXTENSION_INIT1
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>

#define ED_MAX_MAPPINGS 8

typedef struct EdMapping {
    char *outer;
    char *inner;
    char *physical;
} EdMapping;

typedef struct EdState {
    sqlite3 *db;
    int allow_search_chat;
    int installed;
    int internal_query;
    int mapping_count;
    EdMapping mappings[ED_MAX_MAPPINGS];
    char *chat_inner;
    char *chat_id;
} EdState;

typedef struct SearchVtab {
    sqlite3_vtab base;
    EdState *state;
} SearchVtab;

typedef struct SearchCursor {
    sqlite3_vtab_cursor base;
    sqlite3_stmt *stmt;
    int eof;
    sqlite3_int64 rowid;
    double rank;
} SearchCursor;

static int search_connect(sqlite3 *db, void *pAux, int argc, const char *const *argv,
                          sqlite3_vtab **ppVtab, char **pzErr);
static int search_best_index(sqlite3_vtab *pVtab, sqlite3_index_info *pIdxInfo);
static int search_disconnect(sqlite3_vtab *pVtab);
static int search_open(sqlite3_vtab *pVtab, sqlite3_vtab_cursor **ppCursor);
static int search_close(sqlite3_vtab_cursor *pCur);
static int search_filter(sqlite3_vtab_cursor *pCur, int idxNum, const char *idxStr,
                         int argc, sqlite3_value **argv);
static int search_next(sqlite3_vtab_cursor *pCur);
static int search_eof(sqlite3_vtab_cursor *pCur);
static int search_column(sqlite3_vtab_cursor *pCur, sqlite3_context *ctx, int i);
static int search_rowid(sqlite3_vtab_cursor *pCur, sqlite3_int64 *pRowid);

static sqlite3_module search_module = {
    1,
    NULL,
    search_connect,
    search_best_index,
    search_disconnect,
    NULL,
    search_open,
    search_close,
    search_filter,
    search_next,
    search_eof,
    search_column,
    search_rowid,
    NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL
};

static int string_equals_ignore_case(const char *a, const char *b) {
    if (a == NULL || b == NULL) return 0;
    while (*a && *b) {
        if (tolower((unsigned char)*a) != tolower((unsigned char)*b)) return 0;
        a++;
        b++;
    }
    return *a == *b;
}

static int string_starts_with_ignore_case(const char *str, const char *prefix) {
    if (str == NULL || prefix == NULL) return 0;
    while (*prefix) {
        if (*str == '\0') return 0;
        if (tolower((unsigned char)*str) != tolower((unsigned char)*prefix)) return 0;
        str++;
        prefix++;
    }
    return 1;
}

static void free_state(EdState *state) {
    if (state == NULL) return;
    for (int i = 0; i < state->mapping_count; i++) {
        free(state->mappings[i].outer);
        free(state->mappings[i].inner);
        free(state->mappings[i].physical);
    }
    free(state->chat_inner);
    free(state->chat_id);
    free(state);
}

static void state_destroy(void *p) {
    free_state((EdState *)p);
}

static int allow_function(const char *name) {
    if (name == NULL) return 0;
    if (string_equals_ignore_case(name, "load_extension")) return 0;
    if (string_equals_ignore_case(name, "zeroblob")) return 0;
    if (string_equals_ignore_case(name, "randomblob")) return 0;
    if (string_equals_ignore_case(name, "printf")) return 0;
    if (string_equals_ignore_case(name, "format")) return 0;
    if (string_equals_ignore_case(name, "changes")) return 0;
    if (string_equals_ignore_case(name, "total_changes")) return 0;
    if (string_equals_ignore_case(name, "last_insert_rowid")) return 0;
    if (string_equals_ignore_case(name, "fts3_tokenizer")) return 0;
    if (string_equals_ignore_case(name, "readfile")) return 0;
    if (string_equals_ignore_case(name, "writefile")) return 0;
    if (string_equals_ignore_case(name, "edit")) return 0;
    if (string_equals_ignore_case(name, "ed_configure")) return 0;
    if (string_starts_with_ignore_case(name, "sqlite_")) return 0;
    if (string_starts_with_ignore_case(name, "fts3_")) return 0;
    return 1;
}

static int allow_read(const EdState *state, const char *table, const char *schema, const char *source) {
    if (table == NULL) return 0;
    /* CTE 自身的读取；它引用的真实表仍会单独检查。 */
    if (schema == NULL) return 1;
    if (string_equals_ignore_case(table, "json_each") || string_equals_ignore_case(table, "json_tree")) return 1;
    if (state->allow_search_chat && string_equals_ignore_case(table, "search_chat")) return 1;

    if (string_equals_ignore_case(schema, "temp")) {
        for (int i = 0; i < state->mapping_count; i++) {
            const EdMapping *mapping = &state->mappings[i];
            /* 外层视图：允许直接查询，也允许被 CTE 引用。 */
            if (string_equals_ignore_case(table, mapping->outer)) return 1;
            /* 内层视图：只允许从对应的外层视图展开。 */
            if (source != NULL &&
                string_equals_ignore_case(table, mapping->inner) &&
                string_equals_ignore_case(source, mapping->outer)) {
                return 1;
            }
        }
        return 0;
    }
    if (string_equals_ignore_case(schema, "main") && source != NULL) {
        for (int i = 0; i < state->mapping_count; i++) {
            const EdMapping *mapping = &state->mappings[i];
            if (string_equals_ignore_case(table, mapping->physical) &&
                string_equals_ignore_case(source, mapping->inner)) {
                return 1;
            }
        }
    }
    return 0;
}

static int auth_callback(void *pUserData, int action, const char *p1, const char *p2,
                         const char *p3, const char *p4) {
    (void)p4;
    EdState *state = (EdState *)pUserData;
    if (state != NULL && state->internal_query > 0) return SQLITE_OK;
    switch (action) {
        case SQLITE_SELECT:
        case SQLITE_RECURSIVE:
            return SQLITE_OK;
        case SQLITE_READ:
            return allow_read(state, p1, p3, p4) ? SQLITE_OK : SQLITE_DENY;
        case SQLITE_FUNCTION:
            return allow_function(p2) ? SQLITE_OK : SQLITE_DENY;
        default:
            return SQLITE_DENY;
    }
}

static void configure_function(sqlite3_context *ctx, int argc, sqlite3_value **argv) {
    if (argc != 3) {
        sqlite3_result_error(ctx, "ed_configure expects 3 arguments", -1);
        return;
    }
    EdState *state = (EdState *)sqlite3_user_data(ctx);
    if (state == NULL) {
        sqlite3_result_error(ctx, "ed_configure state is missing", -1);
        return;
    }
    if (state->installed) {
        sqlite3_result_error(ctx, "ed_configure has already been called", -1);
        return;
    }
    const char *config = (const char *)sqlite3_value_text(argv[0]);
    if (config == NULL) config = "";
    char *copy = strdup(config);
    if (copy == NULL) {
        sqlite3_result_error_nomem(ctx);
        return;
    }
    char *save = NULL;
    for (char *line = strtok_r(copy, "\n", &save); line != NULL; line = strtok_r(NULL, "\n", &save)) {
        if (*line == '\0') continue;
        char *outer = line;
        char *sep1 = strchr(outer, '|');
        if (sep1 == NULL) continue;
        *sep1 = '\0';
        char *inner = sep1 + 1;
        char *sep2 = strchr(inner, '|');
        if (sep2 == NULL) continue;
        *sep2 = '\0';
        char *physical = sep2 + 1;
        if (state->mapping_count >= ED_MAX_MAPPINGS) {
            free(copy);
            sqlite3_result_error(ctx, "too many view mappings", -1);
            return;
        }
        EdMapping *mapping = &state->mappings[state->mapping_count++];
        mapping->outer = strdup(outer);
        mapping->inner = strdup(inner);
        mapping->physical = strdup(physical);
        if (mapping->outer == NULL || mapping->inner == NULL || mapping->physical == NULL) {
            free(copy);
            sqlite3_result_error_nomem(ctx);
            return;
        }
        if (string_equals_ignore_case(outer, "chat_timeline")) {
            free(state->chat_inner);
            state->chat_inner = strdup(inner);
        }
    }
    free(copy);
    state->allow_search_chat = sqlite3_value_int(argv[1]) != 0;
    const char *chat_id = (const char *)sqlite3_value_text(argv[2]);
    state->chat_id = strdup(chat_id == NULL ? "" : chat_id);
    if (state->chat_id == NULL) {
        sqlite3_result_error_nomem(ctx);
        return;
    }
    if (state->allow_search_chat && state->chat_id[0] == '\0') {
        sqlite3_result_error(ctx, "search_chat requires a chat id", -1);
        return;
    }
    if (state->allow_search_chat && state->chat_inner == NULL) {
        sqlite3_result_error(ctx, "search_chat requires the chat_timeline mapping", -1);
        return;
    }
    int rc = sqlite3_set_authorizer(state->db, auth_callback, state);
    if (rc != SQLITE_OK) {
        sqlite3_result_error(ctx, "cannot install authorizer", -1);
        return;
    }
    state->installed = 1;
    sqlite3_result_int(ctx, 1);
}

/* search_chat：只读表值函数。 */

static int search_connect(sqlite3 *db, void *pAux, int argc, const char *const *argv,
                          sqlite3_vtab **ppVtab, char **pzErr) {
    (void)argc;
    (void)argv;
    EdState *state = (EdState *)pAux;
    if (state == NULL || !state->allow_search_chat) {
        *pzErr = sqlite3_mprintf("search_chat is not available on this connection");
        return SQLITE_ERROR;
    }
    SearchVtab *vtab = (SearchVtab *)calloc(1, sizeof(SearchVtab));
    if (vtab == NULL) return SQLITE_NOMEM;
    vtab->state = state;
    int rc = sqlite3_declare_vtab(db, "CREATE TABLE x(seq INTEGER, rank REAL, keyword TEXT HIDDEN)");
    if (rc != SQLITE_OK) {
        free(vtab);
        return rc;
    }
    *ppVtab = &vtab->base;
    return SQLITE_OK;
}

static int search_best_index(sqlite3_vtab *pVtab, sqlite3_index_info *pIdxInfo) {
    (void)pVtab;
    int keyword_index = -1;
    for (int i = 0; i < pIdxInfo->nConstraint; i++) {
        if (pIdxInfo->aConstraint[i].iColumn == 2 &&
            pIdxInfo->aConstraint[i].op == SQLITE_INDEX_CONSTRAINT_EQ) {
            keyword_index = i;
            break;
        }
    }
    if (keyword_index < 0) {
        pIdxInfo->idxNum = 0;
        pIdxInfo->estimatedCost = 1.0e9;
        return SQLITE_OK;
    }
    pIdxInfo->aConstraintUsage[keyword_index].argvIndex = 1;
    pIdxInfo->aConstraintUsage[keyword_index].omit = 1;
    pIdxInfo->idxNum = 1;
    /* 行数估计必须很小：否则与 chat_timeline 联查时，规划器会把时间线视图放在外层，
     * 对每一行重跑一次全文检索。全文检索应固定在外层，时间线按 seq 查主键。 */
    pIdxInfo->estimatedCost = 1.0;
    pIdxInfo->estimatedRows = 1;
    return SQLITE_OK;
}

static int search_disconnect(sqlite3_vtab *pVtab) {
    free(pVtab);
    return SQLITE_OK;
}

static int search_open(sqlite3_vtab *pVtab, sqlite3_vtab_cursor **ppCursor) {
    SearchCursor *cursor = (SearchCursor *)calloc(1, sizeof(SearchCursor));
    if (cursor == NULL) return SQLITE_NOMEM;
    cursor->base.pVtab = pVtab;
    cursor->eof = 1;
    *ppCursor = &cursor->base;
    return SQLITE_OK;
}

static int search_close(sqlite3_vtab_cursor *pCur) {
    SearchCursor *cursor = (SearchCursor *)pCur;
    if (cursor->stmt != NULL) {
        sqlite3_finalize(cursor->stmt);
        cursor->stmt = NULL;
    }
    free(cursor);
    return SQLITE_OK;
}

static int search_filter(sqlite3_vtab_cursor *pCur, int idxNum, const char *idxStr,
                         int argc, sqlite3_value **argv) {
    (void)idxStr;
    SearchCursor *cursor = (SearchCursor *)pCur;
    SearchVtab *vtab = (SearchVtab *)pCur->pVtab;
    if (cursor->stmt != NULL) {
        sqlite3_finalize(cursor->stmt);
        cursor->stmt = NULL;
    }
    cursor->eof = 1;
    if (idxNum != 1 || argc < 1) return SQLITE_OK;
    const char *keyword = (const char *)sqlite3_value_text(argv[0]);
    if (keyword == NULL || *keyword == '\0') return SQLITE_OK;

    char *sql = sqlite3_mprintf(
        "SELECT chat_timeline_fts.rowid AS seq, bm25(chat_timeline_fts) AS rank "
        "FROM main.chat_timeline_fts "
        "JOIN temp.\"%s\" AS c ON c.seq = chat_timeline_fts.rowid "
        "WHERE chat_timeline_fts MATCH _ed_fts_query(?1, ?2) "
        "ORDER BY rank",
        vtab->state->chat_inner);
    if (sql == NULL) return SQLITE_NOMEM;

    vtab->state->internal_query++;
    int rc = sqlite3_prepare_v2(vtab->state->db, sql, -1, &cursor->stmt, NULL);
    sqlite3_free(sql);
    if (rc != SQLITE_OK) {
        vtab->state->internal_query--;
        vtab->base.zErrMsg = sqlite3_mprintf("search_chat prepare failed: %s", sqlite3_errmsg(vtab->state->db));
        return rc;
    }
    sqlite3_bind_text(cursor->stmt, 1, keyword, -1, SQLITE_TRANSIENT);
    if (vtab->state->chat_id == NULL || vtab->state->chat_id[0] == '\0') {
        sqlite3_bind_null(cursor->stmt, 2);
    } else {
        sqlite3_bind_text(cursor->stmt, 2, vtab->state->chat_id, -1, SQLITE_TRANSIENT);
    }
    rc = sqlite3_step(cursor->stmt);
    vtab->state->internal_query--;
    if (rc == SQLITE_ROW) {
        cursor->rowid = sqlite3_column_int64(cursor->stmt, 0);
        cursor->rank = sqlite3_column_double(cursor->stmt, 1);
        cursor->eof = 0;
        return SQLITE_OK;
    }
    if (rc == SQLITE_DONE) {
        cursor->eof = 1;
        return SQLITE_OK;
    }
    vtab->base.zErrMsg = sqlite3_mprintf("search_chat step failed: %s", sqlite3_errmsg(vtab->state->db));
    return rc;
}

static int search_next(sqlite3_vtab_cursor *pCur) {
    SearchCursor *cursor = (SearchCursor *)pCur;
    if (cursor->stmt == NULL || cursor->eof) return SQLITE_OK;
    int rc = sqlite3_step(cursor->stmt);
    if (rc == SQLITE_ROW) {
        cursor->rowid = sqlite3_column_int64(cursor->stmt, 0);
        cursor->rank = sqlite3_column_double(cursor->stmt, 1);
        cursor->eof = 0;
        return SQLITE_OK;
    }
    if (rc == SQLITE_DONE) {
        cursor->eof = 1;
        return SQLITE_OK;
    }
    SearchVtab *vtab = (SearchVtab *)pCur->pVtab;
    vtab->base.zErrMsg = sqlite3_mprintf("search_chat step failed: %s", sqlite3_errmsg(vtab->state->db));
    return rc;
}

static int search_eof(sqlite3_vtab_cursor *pCur) {
    return ((SearchCursor *)pCur)->eof;
}

static int search_column(sqlite3_vtab_cursor *pCur, sqlite3_context *ctx, int i) {
    SearchCursor *cursor = (SearchCursor *)pCur;
    switch (i) {
        case 0:
            sqlite3_result_int64(ctx, cursor->rowid);
            return SQLITE_OK;
        case 1:
            sqlite3_result_double(ctx, cursor->rank);
            return SQLITE_OK;
        default:
            sqlite3_result_null(ctx);
            return SQLITE_OK;
    }
}

static int search_rowid(sqlite3_vtab_cursor *pCur, sqlite3_int64 *pRowid) {
    *pRowid = ((SearchCursor *)pCur)->rowid;
    return SQLITE_OK;
}

#ifdef _WIN32
__declspec(dllexport)
#endif
int sqlite3_edelweiss_init(sqlite3 *db, char **pzErrMsg, const sqlite3_api_routines *pApi) {
    SQLITE_EXTENSION_INIT2(pApi);
    (void)pzErrMsg;
    EdState *state = (EdState *)calloc(1, sizeof(EdState));
    if (state == NULL) return SQLITE_NOMEM;
    state->db = db;
    int rc = sqlite3_create_module_v2(db, "search_chat", &search_module, state, state_destroy);
    if (rc != SQLITE_OK) {
        free_state(state);
        return rc;
    }
    rc = sqlite3_create_function_v2(
        db, "ed_configure", 3, SQLITE_UTF8, state,
        configure_function, NULL, NULL, NULL);
    if (rc != SQLITE_OK) return rc;
    return SQLITE_OK;
}

#ifdef _WIN32
__declspec(dllexport)
#endif
int sqlite3_edelweiss_sqlite_ext_init(sqlite3 *db, char **pzErrMsg, const sqlite3_api_routines *pApi) {
    return sqlite3_edelweiss_init(db, pzErrMsg, pApi);
}
