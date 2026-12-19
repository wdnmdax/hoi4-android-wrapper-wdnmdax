/* HOI4 Launcher - lightweight mod manager for the phone build.
 * SPDX-License-Identifier: MIT
 *
 * The program is intentionally dependency-light: plain Win32/GDI, a
 * bundled Chinese font, and no runtime beyond Wine's system DLLs.  It
 * manages local mods only; no network or Steam access is performed.
 */

#define UNICODE
#define _UNICODE
#define _WIN32_WINNT 0x0601
#define _WIN32_IE 0x0600

#include <windows.h>
#include <windowsx.h>
#include <shlobj.h>
#include <shellapi.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdarg.h>
#include <string.h>
#include <wchar.h>
#include <math.h>

#ifndef ARRAY_LEN
#define ARRAY_LEN(a) (sizeof(a) / sizeof((a)[0]))
#endif

#define MAX_MODS 1024
#define MAX_DLCS 512
#define MAX_PROFILES 16
#define PATH_CAP 2048
#define TEXT_CAP 8192
#define GAME_VERSION_TEXT L"1.20.2"

/* ------------------------------------------------------------------ */
/* small string / file helpers                                         */
/* ------------------------------------------------------------------ */

typedef struct {
    char *data;
    size_t len;
    size_t cap;
} SB;

typedef struct {
    wchar_t name[256];
    wchar_t version[128];
    wchar_t supported[128];
    wchar_t path[512];
    wchar_t fileRel[512];
    int depCount;
    int folderOk;
    int versionOk;
    int enabled;
} ModInfo;

typedef struct {
    wchar_t gameDir[PATH_CAP];
    wchar_t language[64];
    double guiScale;
    int lowMemory;
    int ultraLow;
    int activeProfile;
    int profileCount;
    wchar_t *profileEnabled[MAX_PROFILES];
} Config;

static wchar_t g_exeDir[PATH_CAP];
static wchar_t g_docsDir[PATH_CAP];
static wchar_t g_userDir[PATH_CAP];
static wchar_t g_modDir[PATH_CAP];
static wchar_t g_cfgPath[PATH_CAP];
static wchar_t g_settingsPath[PATH_CAP];
static wchar_t g_dlcPath[PATH_CAP];
static wchar_t g_ultraBackupPath[PATH_CAP];
static wchar_t g_ultraDxvkPath[PATH_CAP];

static ModInfo g_mods[MAX_MODS];
static int g_modCount = 0;
static wchar_t g_dlcFiles[MAX_DLCS][512];
static int g_dlcFileCount = 0;
static int g_dlcDisabledCount = 0;
static int g_dlcAllDisabled = 0;
static Config g_cfg;
static int g_configExists = 0;

static void *xmalloc(size_t n)
{
    void *p = malloc(n ? n : 1);
    if (!p) {
        MessageBoxW(NULL, L"内存不足。", L"HOI4 启动器", MB_ICONERROR | MB_OK);
        ExitProcess(1);
    }
    return p;
}

static wchar_t *wcs_dup(const wchar_t *s)
{
    size_t n = s ? wcslen(s) : 0;
    wchar_t *r = (wchar_t *)xmalloc((n + 1) * sizeof(wchar_t));
    if (n) wmemcpy(r, s, n);
    r[n] = 0;
    return r;
}

static char *str_dup_n(const char *s, size_t n)
{
    char *r = (char *)xmalloc(n + 1);
    if (n) memcpy(r, s, n);
    r[n] = 0;
    return r;
}

static char *str_dup(const char *s)
{
    return str_dup_n(s ? s : "", s ? strlen(s) : 0);
}

static void trim_w(wchar_t *s)
{
    wchar_t *p = s;
    while (*p == L' ' || *p == L'\t' || *p == L'\r' || *p == L'\n') p++;
    if (p != s) wmemmove(s, p, wcslen(p) + 1);
    size_t n = wcslen(s);
    while (n && (s[n - 1] == L' ' || s[n - 1] == L'\t' || s[n - 1] == L'\r' || s[n - 1] == L'\n'))
        s[--n] = 0;
}

static void trim_c(char *s)
{
    char *p = s;
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
    if (p != s) memmove(s, p, strlen(p) + 1);
    size_t n = strlen(s);
    while (n && (s[n - 1] == ' ' || s[n - 1] == '\t' || s[n - 1] == '\r' || s[n - 1] == '\n'))
        s[--n] = 0;
}

static char *utf8_from_wide(const wchar_t *ws)
{
    if (!ws) ws = L"";
    int n = WideCharToMultiByte(CP_UTF8, 0, ws, -1, NULL, 0, NULL, NULL);
    if (n <= 0) return str_dup("");
    char *out = (char *)xmalloc((size_t)n);
    WideCharToMultiByte(CP_UTF8, 0, ws, -1, out, n, NULL, NULL);
    return out;
}

static wchar_t *wide_from_utf8(const char *s)
{
    if (!s) s = "";
    int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, NULL, 0);
    if (n <= 0) return wcs_dup(L"");
    wchar_t *out = (wchar_t *)xmalloc((size_t)n * sizeof(wchar_t));
    MultiByteToWideChar(CP_UTF8, 0, s, -1, out, n);
    return out;
}

static wchar_t *decode_text(const unsigned char *data, DWORD len)
{
    if (!data) return wcs_dup(L"");
    DWORD start = 0;
    UINT cp = CP_UTF8;
    if (len >= 3 && data[0] == 0xEF && data[1] == 0xBB && data[2] == 0xBF) {
        start = 3;
    } else if (len >= 2 && data[0] == 0xFF && data[1] == 0xFE) {
        start = 2;
        size_t n = (len - start) / 2;
        wchar_t *out = (wchar_t *)xmalloc((n + 1) * sizeof(wchar_t));
        memcpy(out, data + start, n * sizeof(wchar_t));
        out[n] = 0;
        return out;
    }

    int wlen = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS,
                                   (LPCCH)data + start, (int)(len - start), NULL, 0);
    if (wlen <= 0) cp = CP_ACP;
    wlen = MultiByteToWideChar(cp, 0, (LPCCH)data + start, (int)(len - start), NULL, 0);
    if (wlen <= 0) return wcs_dup(L"");
    wchar_t *out = (wchar_t *)xmalloc((size_t)(wlen + 1) * sizeof(wchar_t));
    MultiByteToWideChar(cp, 0, (LPCCH)data + start, (int)(len - start), out, wlen);
    out[wlen] = 0;
    return out;
}

static char *read_file_bytes(const wchar_t *path, DWORD *outLen, DWORD maxLen)
{
    if (outLen) *outLen = 0;
    HANDLE h = CreateFileW(path, GENERIC_READ,
                           FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                           NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (h == INVALID_HANDLE_VALUE) return NULL;
    LARGE_INTEGER li;
    if (!GetFileSizeEx(h, &li) || li.QuadPart < 0 || li.QuadPart > (LONGLONG)maxLen) {
        CloseHandle(h);
        return NULL;
    }
    DWORD n = (DWORD)li.QuadPart;
    char *buf = (char *)xmalloc((size_t)n + 1);
    DWORD got = 0;
    if (n && (!ReadFile(h, buf, n, &got, NULL) || got != n)) {
        free(buf);
        CloseHandle(h);
        return NULL;
    }
    CloseHandle(h);
    buf[n] = 0;
    if (outLen) *outLen = n;
    return buf;
}

static BOOL write_file_atomic(const wchar_t *path, const char *data, DWORD len)
{
    wchar_t tmp[PATH_CAP];
    _snwprintf(tmp, ARRAY_LEN(tmp), L"%ls.tmp", path);
    tmp[ARRAY_LEN(tmp) - 1] = 0;
    HANDLE h = CreateFileW(tmp, GENERIC_WRITE, 0, NULL, CREATE_ALWAYS,
                           FILE_ATTRIBUTE_NORMAL, NULL);
    if (h == INVALID_HANDLE_VALUE) return FALSE;
    DWORD wrote = 0;
    BOOL ok = (len == 0) ? TRUE : (WriteFile(h, data, len, &wrote, NULL) && wrote == len);
    CloseHandle(h);
    if (!ok) {
        DeleteFileW(tmp);
        return FALSE;
    }
    if (!MoveFileExW(tmp, path, MOVEFILE_REPLACE_EXISTING)) {
        DeleteFileW(tmp);
        return FALSE;
    }
    return TRUE;
}

static BOOL file_exists_w(const wchar_t *p)
{
    DWORD a = GetFileAttributesW(p);
    return a != INVALID_FILE_ATTRIBUTES && !(a & FILE_ATTRIBUTE_DIRECTORY);
}

static BOOL dir_exists_w(const wchar_t *p)
{
    DWORD a = GetFileAttributesW(p);
    return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY);
}

static void ensure_dir_w(const wchar_t *p)
{
    if (!p || !*p) return;
    SHCreateDirectoryExW(NULL, p, NULL);
}

static void join_path(wchar_t *out, size_t cap, const wchar_t *a, const wchar_t *b)
{
    if (!a) a = L"";
    if (!b) b = L"";
    if (!*b) {
        wcsncpy(out, a, cap - 1); out[cap - 1] = 0; return;
    }
    size_t la = wcslen(a);
    BOOL sep = la > 0 && a[la - 1] != L'\\' && a[la - 1] != L'/';
    _snwprintf(out, cap, L"%ls%ls%ls", a, sep ? L"\\" : L"", b);
    out[cap - 1] = 0;
}

static void normalize_slashes(wchar_t *s)
{
    for (; *s; ++s) if (*s == L'/') *s = L'\\';
}

/* ------------------------------------------------------------------ */
/* string builder                                                     */
/* ------------------------------------------------------------------ */

static void sb_grow(SB *b, size_t extra)
{
    size_t need = b->len + extra + 1;
    if (need <= b->cap) return;
    size_t cap = b->cap ? b->cap : 256;
    while (cap < need) cap *= 2;
    char *p = (char *)realloc(b->data, cap);
    if (!p) {
        MessageBoxW(NULL, L"内存不足。", L"HOI4 启动器", MB_ICONERROR | MB_OK);
        ExitProcess(1);
    }
    b->data = p;
    b->cap = cap;
}

static void sb_appendn(SB *b, const char *s, size_t n)
{
    sb_grow(b, n);
    if (n) memcpy(b->data + b->len, s, n);
    b->len += n;
    b->data[b->len] = 0;
}

static void sb_append(SB *b, const char *s)
{
    sb_appendn(b, s ? s : "", s ? strlen(s) : 0);
}

static void sb_appendw(SB *b, const wchar_t *ws)
{
    char *u = utf8_from_wide(ws);
    sb_append(b, u);
    free(u);
}

static void sb_printf(SB *b, const wchar_t *fmt, ...)
{
    wchar_t tmp[4096];
    va_list ap;
    va_start(ap, fmt);
    vswprintf(tmp, ARRAY_LEN(tmp), fmt, ap);
    va_end(ap);
    tmp[ARRAY_LEN(tmp) - 1] = 0;
    sb_appendw(b, tmp);
}

static void sb_free(SB *b)
{
    free(b->data);
    b->data = NULL;
    b->len = b->cap = 0;
}

/* ------------------------------------------------------------------ */
/* filesystem discovery                                               */
/* ------------------------------------------------------------------ */

static void init_paths(void)
{
    wchar_t modName[PATH_CAP];
    GetModuleFileNameW(NULL, g_exeDir, ARRAY_LEN(g_exeDir));
    wchar_t *slash = wcsrchr(g_exeDir, L'\\');
    if (slash) *slash = 0;
    else g_exeDir[0] = 0;

    g_docsDir[0] = 0;
    if (SHGetFolderPathW(NULL, CSIDL_PERSONAL, NULL, SHGFP_TYPE_CURRENT, g_docsDir) != S_OK) {
        wchar_t profile[PATH_CAP];
        if (GetEnvironmentVariableW(L"USERPROFILE", profile, ARRAY_LEN(profile)) == 0)
            wcscpy(profile, L"C:\\users\\wineuser");
        join_path(g_docsDir, ARRAY_LEN(g_docsDir), profile, L"Documents");
    }
    ensure_dir_w(g_docsDir);

    join_path(g_userDir, ARRAY_LEN(g_userDir), g_docsDir, L"Paradox Interactive");
    join_path(modName, ARRAY_LEN(modName), g_userDir, L"Hearts of Iron IV");
    wcsncpy(g_userDir, modName, ARRAY_LEN(g_userDir) - 1);
    g_userDir[ARRAY_LEN(g_userDir) - 1] = 0;
    ensure_dir_w(g_userDir);

    join_path(g_modDir, ARRAY_LEN(g_modDir), g_userDir, L"mod");
    ensure_dir_w(g_modDir);

    join_path(g_cfgPath, ARRAY_LEN(g_cfgPath), g_exeDir, L"launcher.ini");
    join_path(g_settingsPath, ARRAY_LEN(g_settingsPath), g_userDir, L"settings.txt");
    join_path(g_dlcPath, ARRAY_LEN(g_dlcPath), g_userDir, L"dlc_load.json");
    join_path(g_ultraBackupPath, ARRAY_LEN(g_ultraBackupPath), g_exeDir,
              L"settings.before-ultra.bak");
    join_path(g_ultraDxvkPath, ARRAY_LEN(g_ultraDxvkPath), g_exeDir,
              L"ultra45.dxvk.conf");
}

static BOOL try_game_candidate(const wchar_t *raw, wchar_t *out, size_t cap)
{
    wchar_t full[PATH_CAP];
    DWORD n = GetFullPathNameW(raw, ARRAY_LEN(full), full, NULL);
    if (n == 0 || n >= ARRAY_LEN(full)) {
        wcsncpy(full, raw, ARRAY_LEN(full) - 1); full[ARRAY_LEN(full) - 1] = 0;
    }
    wchar_t exe[PATH_CAP];
    join_path(exe, ARRAY_LEN(exe), full, L"hoi4.exe");
    if (file_exists_w(exe)) {
        wcsncpy(out, full, cap - 1); out[cap - 1] = 0;
        return TRUE;
    }
    return FALSE;
}

static BOOL detect_game_dir(wchar_t *out, size_t cap)
{
    wchar_t cand[PATH_CAP];

    join_path(cand, ARRAY_LEN(cand), g_exeDir, L"..\\HOI4\\Hearts of Iron IV");
    if (try_game_candidate(cand, out, cap)) return TRUE;

    join_path(cand, ARRAY_LEN(cand), g_exeDir, L"Hearts of Iron IV");
    if (try_game_candidate(cand, out, cap)) return TRUE;

    if (try_game_candidate(L"C:\\HOI4\\Hearts of Iron IV", out, cap)) return TRUE;
    if (try_game_candidate(L"C:\\game\\Hearts of Iron IV", out, cap)) return TRUE;
    if (try_game_candidate(L"C:\\game\\steamapps\\common\\Hearts of Iron IV", out, cap)) return TRUE;
    if (try_game_candidate(L"C:\\Games\\Hearts of Iron IV", out, cap)) return TRUE;
    if (try_game_candidate(L"C:\\HOI4", out, cap)) return TRUE;
    return FALSE;
}

static BOOL game_dir_valid(const wchar_t *dir)
{
    wchar_t exe[PATH_CAP];
    if (!dir || !*dir) return FALSE;
    join_path(exe, ARRAY_LEN(exe), dir, L"hoi4.exe");
    return file_exists_w(exe);
}

/* ------------------------------------------------------------------ */
/* launcher.ini                                                       */
/* ------------------------------------------------------------------ */

static void config_clear_profiles(void)
{
    for (int i = 0; i < MAX_PROFILES; ++i) {
        free(g_cfg.profileEnabled[i]);
        g_cfg.profileEnabled[i] = NULL;
    }
}

static void config_set_profile(int idx, const wchar_t *s)
{
    if (idx < 0 || idx >= MAX_PROFILES) return;
    free(g_cfg.profileEnabled[idx]);
    g_cfg.profileEnabled[idx] = wcs_dup(s ? s : L"");
}

static void config_defaults(void)
{
    config_clear_profiles();
    g_cfg.gameDir[0] = 0;
    detect_game_dir(g_cfg.gameDir, ARRAY_LEN(g_cfg.gameDir));
    wcscpy(g_cfg.language, L"l_simp_chinese");
    g_cfg.guiScale = 1.5;
    g_cfg.lowMemory = 1;
    g_cfg.ultraLow = 0;
    g_cfg.activeProfile = 0;
    g_cfg.profileCount = 1;
    config_set_profile(0, L"");
}

static BOOL config_load(void)
{
    config_defaults();
    DWORD len = 0;
    char *data = read_file_bytes(g_cfgPath, &len, 16 * 1024 * 1024);
    if (!data) {
        g_configExists = 0;
        return FALSE;
    }
    g_configExists = 1;

    char *p = data;
    if (len >= 3 && (unsigned char)p[0] == 0xEF &&
        (unsigned char)p[1] == 0xBB && (unsigned char)p[2] == 0xBF)
        p += 3;

    int explicitCount = -1;
    int maxLoaded = -1;

    while (*p) {
        char *nl = strchr(p, '\n');
        size_t l = nl ? (size_t)(nl - p) : strlen(p);
        char *line = str_dup_n(p, l);
        p = nl ? nl + 1 : p + l;
        trim_c(line);
        if (!*line || *line == '#' || *line == ';' || *line == '[') {
            free(line);
            continue;
        }
        char *eq = strchr(line, '=');
        if (!eq) {
            free(line);
            continue;
        }
        *eq = 0;
        char *key = line;
        char *val = eq + 1;
        trim_c(key);
        trim_c(val);

        wchar_t *wval = wide_from_utf8(val);
        if (_stricmp(key, "GameDir") == 0) {
            wcsncpy(g_cfg.gameDir, wval, ARRAY_LEN(g_cfg.gameDir) - 1);
            g_cfg.gameDir[ARRAY_LEN(g_cfg.gameDir) - 1] = 0;
        } else if (_stricmp(key, "Language") == 0) {
            wcsncpy(g_cfg.language, wval, ARRAY_LEN(g_cfg.language) - 1);
            g_cfg.language[ARRAY_LEN(g_cfg.language) - 1] = 0;
        } else if (_stricmp(key, "GuiScale") == 0) {
            double d = wcstod(wval, NULL);
            if (d >= 0.5 && d <= 1.5) g_cfg.guiScale = d;
        } else if (_stricmp(key, "LowMemory") == 0) {
            g_cfg.lowMemory = _wtoi(wval) ? 1 : 0;
        } else if (_stricmp(key, "UltraLow") == 0) {
            g_cfg.ultraLow = _wtoi(wval) ? 1 : 0;
        } else if (_stricmp(key, "ActiveProfile") == 0) {
            g_cfg.activeProfile = _wtoi(wval);
        } else if (_stricmp(key, "ProfileCount") == 0) {
            explicitCount = _wtoi(wval);
        } else if (_strnicmp(key, "ProfileEnabled", 14) == 0) {
            int idx = atoi(key + 14);
            if (idx >= 0 && idx < MAX_PROFILES) {
                config_set_profile(idx, wval);
                if (idx > maxLoaded) maxLoaded = idx;
            }
        }
        free(wval);
        free(line);
    }
    free(data);

    int count = explicitCount > 0 ? explicitCount : (maxLoaded + 1);
    if (count < 1) count = 1;
    if (count > MAX_PROFILES) count = MAX_PROFILES;
    g_cfg.profileCount = count;
    for (int i = 0; i < count; ++i)
        if (!g_cfg.profileEnabled[i]) config_set_profile(i, L"");

    if (g_cfg.activeProfile < 0) g_cfg.activeProfile = 0;
    if (g_cfg.activeProfile >= g_cfg.profileCount)
        g_cfg.activeProfile = g_cfg.profileCount - 1;

    normalize_slashes(g_cfg.gameDir);
    if (!game_dir_valid(g_cfg.gameDir)) {
        wchar_t detected[PATH_CAP];
        if (detect_game_dir(detected, ARRAY_LEN(detected))) {
            wcsncpy(g_cfg.gameDir, detected, ARRAY_LEN(g_cfg.gameDir) - 1);
            g_cfg.gameDir[ARRAY_LEN(g_cfg.gameDir) - 1] = 0;
        }
    }
    if (!g_cfg.language[0]) wcscpy(g_cfg.language, L"l_simp_chinese");
    if (g_cfg.guiScale < 0.5 || g_cfg.guiScale > 1.5) g_cfg.guiScale = 1.5;
    return TRUE;
}

static BOOL config_save(void)
{
    SB sb = {0};
    sb_append(&sb, "[main]\r\n");
    sb_appendw(&sb, L"GameDir=");
    sb_appendw(&sb, g_cfg.gameDir);
    sb_append(&sb, "\r\nLanguage=");
    sb_appendw(&sb, g_cfg.language);
    sb_append(&sb, "\r\n");
    sb_printf(&sb, L"GuiScale=%.6f\r\n", g_cfg.guiScale);
    sb_printf(&sb, L"LowMemory=%d\r\n", g_cfg.lowMemory);
    sb_printf(&sb, L"UltraLow=%d\r\n", g_cfg.ultraLow);
    sb_printf(&sb, L"ActiveProfile=%d\r\n", g_cfg.activeProfile);
    sb_printf(&sb, L"ProfileCount=%d\r\n", g_cfg.profileCount);
    for (int i = 0; i < g_cfg.profileCount; ++i) {
        sb_printf(&sb, L"ProfileEnabled%d=", i);
        if (g_cfg.profileEnabled[i]) sb_appendw(&sb, g_cfg.profileEnabled[i]);
        sb_append(&sb, "\r\n");
    }
    BOOL ok = write_file_atomic(g_cfgPath, sb.data ? sb.data : "", (DWORD)sb.len);
    sb_free(&sb);
    if (ok) g_configExists = 1;
    return ok;
}

static void config_build_current_enabled(void)
{
    SB sb = {0};
    for (int i = 0; i < g_modCount; ++i) {
        if (!g_mods[i].enabled) continue;
        if (sb.len) sb_append(&sb, "|");
        sb_appendw(&sb, g_mods[i].fileRel);
    }
    wchar_t *w = wide_from_utf8(sb.data ? sb.data : "");
    config_set_profile(g_cfg.activeProfile, w);
    free(w);
    sb_free(&sb);
}

static void config_update_current(void)
{
    config_build_current_enabled();
    config_save();
}

static void config_apply_current(void)
{
    for (int i = 0; i < g_modCount; ++i) g_mods[i].enabled = 0;
    const wchar_t *src = g_cfg.profileEnabled[g_cfg.activeProfile];
    if (!src || !*src) return;
    wchar_t *copy = wcs_dup(src);
    wchar_t *cur = copy;
    while (cur && *cur) {
        wchar_t *sep = wcschr(cur, L'|');
        if (sep) *sep = 0;
        if (*cur) {
            for (int i = 0; i < g_modCount; ++i) {
                if (wcscmp(g_mods[i].fileRel, cur) == 0) {
                    g_mods[i].enabled = 1;
                    break;
                }
            }
        }
        cur = sep ? sep + 1 : NULL;
    }
    free(copy);
}

/* ------------------------------------------------------------------ */
/* .mod scanning                                                      */
/* ------------------------------------------------------------------ */

static BOOL extract_line_value(const wchar_t *s, const wchar_t *key,
                               wchar_t *out, size_t cap)
{
    size_t klen = wcslen(key);
    if (_wcsnicmp(s, key, klen) != 0) return FALSE;
    const wchar_t *p = s + klen;
    while (*p == L' ' || *p == L'\t') p++;
    if (*p != L'=') return FALSE;
    p++;
    while (*p == L' ' || *p == L'\t') p++;

    size_t n = 0;
    if (*p == L'"') {
        p++;
        while (*p && *p != L'"' && n + 1 < cap) {
            if (*p == L'\\' && p[1]) p++;
            out[n++] = *p++;
        }
    } else {
        while (*p && *p != L' ' && *p != L'\t' && *p != L'#' &&
               *p != L'\r' && *p != L'\n' && n + 1 < cap)
            out[n++] = *p++;
    }
    out[n] = 0;
    return TRUE;
}

static void parse_mod_text(const wchar_t *text, ModInfo *m, const wchar_t *fileName)
{
    const wchar_t *p = text ? text : L"";
    BOOL inDeps = FALSE;
    int quoteCount = 0;
    int braces = 0;

    while (*p) {
        const wchar_t *nl = wcschr(p, L'\n');
        size_t len = nl ? (size_t)(nl - p) : wcslen(p);
        wchar_t line[TEXT_CAP];
        if (len >= ARRAY_LEN(line)) len = ARRAY_LEN(line) - 1;
        wmemcpy(line, p, len);
        line[len] = 0;
        if (len && line[len - 1] == L'\r') line[len - 1] = 0;
        p = nl ? nl + 1 : p + len;
        trim_w(line);
        if (!line[0] || line[0] == L'#') {
            if (!nl) break;
            continue;
        }

        if (inDeps) {
            for (const wchar_t *q = line; *q; ++q) if (*q == L'"') quoteCount++;
            if (wcschr(line, L'}')) inDeps = FALSE;
            if (!nl) break;
            continue;
        }
        if (_wcsnicmp(line, L"dependencies", 12) == 0) {
            const wchar_t *brace = wcschr(line, L'{');
            if (brace) {
                inDeps = TRUE;
                for (const wchar_t *q = brace; *q; ++q) if (*q == L'"') quoteCount++;
                if (wcschr(brace, L'}')) inDeps = FALSE;
            }
            if (!nl) break;
            continue;
        }

        /* Track brace blocks such as tags={ ... } but keep scanning; the
         * value keys we need only occur at the top level. */
        for (const wchar_t *q = line; *q; ++q) {
            if (*q == L'{' && braces >= 0) braces++;
            else if (*q == L'}' && braces > 0) braces--;
        }
        if (braces > 0) {
            if (!nl) break;
            continue;
        }
        extract_line_value(line, L"name", m->name, ARRAY_LEN(m->name));
        extract_line_value(line, L"version", m->version, ARRAY_LEN(m->version));
        extract_line_value(line, L"supported_version", m->supported, ARRAY_LEN(m->supported));
        extract_line_value(line, L"path", m->path, ARRAY_LEN(m->path));
        if (!nl) break;
    }

    m->depCount = quoteCount / 2;

    if (!m->name[0]) {
        wchar_t stem[256];
        wcsncpy(stem, fileName, ARRAY_LEN(stem) - 1);
        stem[ARRAY_LEN(stem) - 1] = 0;
        wchar_t *dot = wcsrchr(stem, L'.');
        if (dot && _wcsicmp(dot, L".mod") == 0) *dot = 0;
        wcsncpy(m->name, stem, ARRAY_LEN(m->name) - 1);
        m->name[ARRAY_LEN(m->name) - 1] = 0;
    }

    m->versionOk = (!m->supported[0] || m->supported[0] == L'*' || wcsncmp(m->supported, L"1.20", 4) == 0);
}

static void resolve_mod_path(const wchar_t *rel, wchar_t *out, size_t cap)
{
    out[0] = 0;
    if (!rel || !*rel) return;
    wchar_t buf[PATH_CAP];
    wcsncpy(buf, rel, ARRAY_LEN(buf) - 1);
    buf[ARRAY_LEN(buf) - 1] = 0;
    normalize_slashes(buf);

    if (buf[0] && buf[1] == L':') {
        wcsncpy(out, buf, cap - 1); out[cap - 1] = 0;
        return;
    }
    if (buf[0] == L'\\' && buf[1] == L'\\') {
        wcsncpy(out, buf, cap - 1); out[cap - 1] = 0;
        return;
    }
    join_path(out, cap, g_userDir, buf);
}

static int mod_compare(const void *a, const void *b)
{
    const ModInfo *ma = (const ModInfo *)a;
    const ModInfo *mb = (const ModInfo *)b;
    int c = _wcsicmp(ma->name, mb->name);
    if (c != 0) return c;
    return _wcsicmp(ma->fileRel, mb->fileRel);
}

static void apply_mod_dir_status(ModInfo *m)
{
    wchar_t abs[PATH_CAP];
    resolve_mod_path(m->path, abs, ARRAY_LEN(abs));
    if (!abs[0] && m->fileRel[0]) {
        wchar_t stem[256];
        wcsncpy(stem, m->fileRel, ARRAY_LEN(stem) - 1);
        stem[ARRAY_LEN(stem) - 1] = 0;
        wchar_t *base = wcsrchr(stem, L'/');
        if (!base) base = wcsrchr(stem, L'\\');
        if (base) base++;
        else base = stem;
        wchar_t *dot = wcsrchr(base, L'.');
        if (dot) *dot = 0;
        wchar_t dir[256];
        _snwprintf(dir, ARRAY_LEN(dir), L"mod\\%ls", base);
        dir[ARRAY_LEN(dir) - 1] = 0;
        join_path(abs, ARRAY_LEN(abs), g_userDir, dir);
    }
    if (!abs[0]) {
        m->folderOk = 0;
        return;
    }
    m->folderOk = dir_exists_w(abs);
}

static void scan_mods(void)
{
    g_modCount = 0;
    ensure_dir_w(g_modDir);
    wchar_t pattern[PATH_CAP];
    join_path(pattern, ARRAY_LEN(pattern), g_modDir, L"*.mod");

    WIN32_FIND_DATAW fd;
    HANDLE h = FindFirstFileW(pattern, &fd);
    if (h != INVALID_HANDLE_VALUE) {
        do {
            if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) continue;
            if (g_modCount >= MAX_MODS) break;
            wchar_t full[PATH_CAP];
            join_path(full, ARRAY_LEN(full), g_modDir, fd.cFileName);
            DWORD len = 0;
            char *bytes = read_file_bytes(full, &len, 16 * 1024 * 1024);
            if (!bytes) continue;
            wchar_t *text = decode_text((const unsigned char *)bytes, len);
            ModInfo *m = &g_mods[g_modCount];
            memset(m, 0, sizeof(*m));
            parse_mod_text(text, m, fd.cFileName);
            free(text);
            free(bytes);
            _snwprintf(m->fileRel, ARRAY_LEN(m->fileRel), L"mod/%ls", fd.cFileName);
            m->fileRel[ARRAY_LEN(m->fileRel) - 1] = 0;
            apply_mod_dir_status(m);
            g_modCount++;
        } while (FindNextFileW(h, &fd));
        FindClose(h);
    }

    qsort(g_mods, (size_t)g_modCount, sizeof(ModInfo), mod_compare);
    config_apply_current();
}

/* ------------------------------------------------------------------ */
/* game config files                                                  */
/* ------------------------------------------------------------------ */

static void sb_json_escape(SB *b, const char *s)
{
    for (; *s; ++s) {
        unsigned char c = (unsigned char)*s;
        if (c == '"' || c == '\\') {
            char t[2] = { '\\', (char)c };
            sb_appendn(b, t, 2);
        } else if (c < 0x20) {
            char t[8];
            _snprintf(t, sizeof(t), "\\u%04x", (unsigned)c);
            t[sizeof(t) - 1] = 0;
            sb_append(b, t);
        } else {
            sb_appendn(b, (const char *)&c, 1);
        }
    }
}

/* Extract the array substring beginning at key's value (including []).
 * Returns a malloc'd, NUL-terminated string, or NULL. */
static char *extract_json_array(const char *json, const char *key)
{
    if (!json) return NULL;
    char needle[128];
    _snprintf(needle, sizeof(needle), "\"%s\"", key);
    needle[sizeof(needle) - 1] = 0;
    const char *p = strstr(json, needle);
    if (!p) return NULL;
    p += strlen(needle);
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
    if (*p != ':') return NULL;
    p++;
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
    if (*p != '[') return NULL;
    const char *start = p;
    int depth = 0;
    BOOL inStr = FALSE, esc = FALSE;
    for (; *p; ++p) {
        char c = *p;
        if (inStr) {
            if (esc) esc = FALSE;
            else if (c == '\\') esc = TRUE;
            else if (c == '"') inStr = FALSE;
        } else {
            if (c == '"') inStr = TRUE;
            else if (c == '[') depth++;
            else if (c == ']') {
                depth--;
                if (depth == 0) {
                    size_t n = (size_t)(p - start + 1);
                    return str_dup_n(start, n);
                }
            }
        }
    }
    return NULL;
}

/* Unescape a basic JSON string body into UTF-8. */
static char *json_unescape(const char *s, size_t n)
{
    SB b = {0};
    for (size_t i = 0; i < n; ++i) {
        char c = s[i];
        if (c == '\\' && i + 1 < n) {
            char e = s[++i];
            switch (e) {
            case 'n': c = '\n'; break;
            case 'r': c = '\r'; break;
            case 't': c = '\t'; break;
            case 'b': c = '\b'; break;
            case 'f': c = '\f'; break;
            case '"': c = '"'; break;
            case '\\': c = '\\'; break;
            case '/': c = '/'; break;
            default: c = e; break;
            }
        }
        sb_appendn(&b, &c, 1);
    }
    return b.data ? b.data : str_dup("");
}

static BOOL config_import_enabled_from_dlc(void)
{
    DWORD len = 0;
    char *json = read_file_bytes(g_dlcPath, &len, 16 * 1024 * 1024);
    if (!json) return FALSE;
    char *arr = extract_json_array(json, "enabled_mods");
    free(json);
    if (!arr) return FALSE;

    const char *p = arr + 1;
    BOOL any = FALSE;
    while (*p) {
        while (*p && *p != '"' && *p != ']') p++;
        if (*p != '"') break;
        p++;
        const char *start = p;
        BOOL esc = FALSE;
        while (*p) {
            if (esc) esc = FALSE;
            else if (*p == '\\') esc = TRUE;
            else if (*p == '"') break;
            p++;
        }
        if (*p != '"') break;
        char *val = json_unescape(start, (size_t)(p - start));
        p++;
        wchar_t *wval = wide_from_utf8(val);
        for (int i = 0; i < g_modCount; ++i) {
            if (wcscmp(g_mods[i].fileRel, wval) == 0) {
                g_mods[i].enabled = 1;
                any = TRUE;
                break;
            }
        }
        free(wval);
        free(val);
    }
    free(arr);
    if (any) {
        config_build_current_enabled();
        config_save();
    }
    return any;
}

typedef struct {
    const char *key;
    const char *value;
} LowMemorySetting;

static const LowMemorySetting g_lowMemorySettings[] = {
    { "multi_sampling", "0" },
    { "texture_quality", "0" },
    { "maxanisotropy", "0" },
    { "shadows", "no" },
    { "disable_3d_model_viewer", "yes" },
    { "draw_trees", "no" },
    { "draw_weather_effects", "no" },
    { "draw_water_reflections", "no" },
    { "draw_bloom", "no" },
    { "draw_sky", "no" },
    { "draw_citysprawl", "no" },
    { "draw_shadows", "no" },
    { "draw_postfx", "no" },
    { "draw_hires_terrain", "no" },
    { "high_gfx_shaders", "no" },
    { "draw_map_full_res", "no" },
};

static const LowMemorySetting *low_memory_setting_for(const char *line)
{
    for (size_t i = 0; i < ARRAY_LEN(g_lowMemorySettings); ++i) {
        const LowMemorySetting *s = &g_lowMemorySettings[i];
        size_t n = strlen(s->key);
        if (_strnicmp(line, s->key, n) == 0 && line[n] == '=') return s;
    }
    return NULL;
}

/* The ultra-low profile keeps the resolution, GUI scale and texture quality
 * unchanged.  Every map drawing option except rivers and weather is disabled. */
static const LowMemorySetting g_ultraLowSettings[] = {
    { "draw_terrain", "no" },
    { "draw_water", "no" },
    { "draw_borders", "no" },
    { "draw_trees", "no" },
    { "draw_rivers", "yes" },
    { "draw_postfx", "no" },
    { "draw_sky", "no" },
    { "draw_bloom", "no" },
    { "draw_tooltips", "no" },
    { "draw_hires_terrain", "no" },
    { "draw_citysprawl", "no" },
    { "draw_shadows", "no" },
    { "draw_weather_effects", "yes" },
    { "draw_water_reflections", "no" },
    { "draw_units", "no" },
    { "draw_buildings", "no" },
    { "high_gfx_shaders", "no" },
    { "draw_map_full_res", "no" },
    { "shadows", "no" },
    { "disable_3d_model_viewer", "yes" },
};

static const LowMemorySetting *ultra_low_setting_for(const char *line)
{
    for (size_t i = 0; i < ARRAY_LEN(g_ultraLowSettings); ++i) {
        const LowMemorySetting *s = &g_ultraLowSettings[i];
        size_t n = strlen(s->key);
        if (_strnicmp(line, s->key, n) == 0 && line[n] == '=') return s;
    }
    return NULL;
}

static BOOL write_game_settings(void)
{
    DWORD len = 0;
    char *existing = read_file_bytes(g_settingsPath, &len, 1 * 1024 * 1024);
    SB out = {0};
    BOOL foundLang = FALSE, foundScale = FALSE;

    if (existing) {
        char *p = existing;
        if (len >= 3 && (unsigned char)p[0] == 0xEF &&
            (unsigned char)p[1] == 0xBB && (unsigned char)p[2] == 0xBF)
            p += 3;
        while (*p) {
            char *nl = strchr(p, '\n');
            size_t l = nl ? (size_t)(nl - p) : strlen(p);
            char *line = str_dup_n(p, l);
            p = nl ? nl + 1 : p + l;
            size_t ll = strlen(line);
            while (ll && (line[ll - 1] == '\r' || line[ll - 1] == '\n')) line[--ll] = 0;
            char *t = line;
            while (*t == ' ' || *t == '\t') t++;
            const LowMemorySetting *lm = g_cfg.ultraLow
                    ? ultra_low_setting_for(t) : NULL;
            if (!lm && g_cfg.lowMemory) lm = low_memory_setting_for(t);
            if (lm) {
                sb_append(&out, "\t");
                sb_append(&out, lm->key);
                sb_append(&out, "=");
                sb_append(&out, lm->value);
                sb_append(&out, "\r\n");
            } else if (_strnicmp(t, "language=", 9) == 0) {
                sb_append(&out, "language=");
                sb_appendw(&out, g_cfg.language);
                sb_append(&out, "\r\n");
                foundLang = TRUE;
            } else if (_strnicmp(t, "gui_scale=", 10) == 0) {
                char tmp[64];
                _snprintf(tmp, sizeof(tmp), "gui_scale=%.6f", g_cfg.guiScale);
                tmp[sizeof(tmp) - 1] = 0;
                sb_append(&out, tmp);
                sb_append(&out, "\r\n");
                foundScale = TRUE;
            } else {
                sb_append(&out, line);
                sb_append(&out, "\r\n");
            }
            free(line);
        }
        free(existing);
    }
    if (!foundLang) {
        sb_append(&out, "language=");
        sb_appendw(&out, g_cfg.language);
        sb_append(&out, "\r\n");
    }
    if (!foundScale) {
        char tmp[64];
        _snprintf(tmp, sizeof(tmp), "gui_scale=%.6f", g_cfg.guiScale);
        tmp[sizeof(tmp) - 1] = 0;
        sb_append(&out, tmp);
        sb_append(&out, "\r\n");
    }
    BOOL ok = write_file_atomic(g_settingsPath, out.data ? out.data : "", (DWORD)out.len);
    sb_free(&out);
    return ok;
}

static BOOL write_dlc_load_with_disabled(const char *disabledOverride)
{
    DWORD len = 0;
    char *existing = read_file_bytes(g_dlcPath, &len, 16 * 1024 * 1024);
    char *disabled = disabledOverride ? str_dup(disabledOverride)
            : (existing ? extract_json_array(existing, "disabled_dlcs") : NULL);
    free(existing);

    SB out = {0};
    sb_append(&out, "{\r\n    \"disabled_dlcs\": ");
    sb_append(&out, disabled ? disabled : "[]");
    sb_append(&out, ",\r\n    \"enabled_mods\": [\r\n");
    int first = 1;
    for (int i = 0; i < g_modCount; ++i) {
        if (!g_mods[i].enabled) continue;
        if (!first) sb_append(&out, ",\r\n");
        first = 0;
        sb_append(&out, "        \"");
        char *u = utf8_from_wide(g_mods[i].fileRel);
        sb_json_escape(&out, u);
        free(u);
        sb_append(&out, "\"");
    }
    if (!first) sb_append(&out, "\r\n");
    sb_append(&out, "    ]\r\n}\r\n");
    free(disabled);
    BOOL ok = write_file_atomic(g_dlcPath, out.data ? out.data : "", (DWORD)out.len);
    sb_free(&out);
    return ok;
}

static BOOL write_dlc_load(void)
{
    return write_dlc_load_with_disabled(NULL);
}

static BOOL ends_with_dlc(const wchar_t *name)
{
    size_t n = wcslen(name);
    return n > 4 && _wcsicmp(name + n - 4, L".dlc") == 0;
}

static void dlc_add_relative(const wchar_t *relative)
{
    if (g_dlcFileCount >= MAX_DLCS) return;
    wcsncpy(g_dlcFiles[g_dlcFileCount], relative,
            ARRAY_LEN(g_dlcFiles[g_dlcFileCount]) - 1);
    g_dlcFiles[g_dlcFileCount][ARRAY_LEN(g_dlcFiles[g_dlcFileCount]) - 1] = 0;
    for (wchar_t *p = g_dlcFiles[g_dlcFileCount]; *p; ++p) {
        if (*p == L'\\') *p = L'/';
    }
    g_dlcFileCount++;
}

static void dlc_refresh_state(void)
{
    g_dlcDisabledCount = 0;
    g_dlcAllDisabled = 0;
    if (g_dlcFileCount <= 0) return;

    DWORD len = 0;
    char *json = read_file_bytes(g_dlcPath, &len, 16 * 1024 * 1024);
    if (!json) return;
    char *arr = extract_json_array(json, "disabled_dlcs");
    free(json);
    if (!arr) return;

    for (int i = 0; i < g_dlcFileCount; ++i) {
        char *u = utf8_from_wide(g_dlcFiles[i]);
        SB quoted = {0};
        sb_append(&quoted, "\"");
        sb_json_escape(&quoted, u);
        sb_append(&quoted, "\"");
        if (quoted.data && strstr(arr, quoted.data)) g_dlcDisabledCount++;
        sb_free(&quoted);
        free(u);
    }
    free(arr);
    g_dlcAllDisabled = g_dlcDisabledCount == g_dlcFileCount;
}

static void dlc_scan(void)
{
    g_dlcFileCount = 0;
    g_dlcDisabledCount = 0;
    g_dlcAllDisabled = 0;
    if (!game_dir_valid(g_cfg.gameDir)) return;

    wchar_t dlcDir[PATH_CAP];
    join_path(dlcDir, ARRAY_LEN(dlcDir), g_cfg.gameDir, L"dlc");

    WIN32_FIND_DATAW fd;
    wchar_t pattern[PATH_CAP];
    _snwprintf(pattern, ARRAY_LEN(pattern), L"%ls\\*", dlcDir);
    pattern[ARRAY_LEN(pattern) - 1] = 0;
    HANDLE h = FindFirstFileW(pattern, &fd);
    if (h != INVALID_HANDLE_VALUE) {
        do {
            if (wcscmp(fd.cFileName, L".") == 0
                || wcscmp(fd.cFileName, L"..") == 0) continue;
            if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
                wchar_t subpattern[PATH_CAP];
                _snwprintf(subpattern, ARRAY_LEN(subpattern), L"%ls\\%ls\\*.dlc",
                           dlcDir, fd.cFileName);
                subpattern[ARRAY_LEN(subpattern) - 1] = 0;
                WIN32_FIND_DATAW dfd;
                HANDLE dh = FindFirstFileW(subpattern, &dfd);
                if (dh != INVALID_HANDLE_VALUE) {
                    do {
                        if (dfd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) continue;
                        wchar_t rel[512];
                        _snwprintf(rel, ARRAY_LEN(rel), L"dlc\\%ls\\%ls",
                                   fd.cFileName, dfd.cFileName);
                        rel[ARRAY_LEN(rel) - 1] = 0;
                        dlc_add_relative(rel);
                    } while (FindNextFileW(dh, &dfd));
                    FindClose(dh);
                }
            } else if (ends_with_dlc(fd.cFileName)) {
                wchar_t rel[512];
                _snwprintf(rel, ARRAY_LEN(rel), L"dlc\\%ls", fd.cFileName);
                rel[ARRAY_LEN(rel) - 1] = 0;
                dlc_add_relative(rel);
            }
        } while (FindNextFileW(h, &fd));
        FindClose(h);
    }
    dlc_refresh_state();
}

static void toggle_all_dlc(void)
{
    if (g_dlcFileCount <= 0) return;
    if (g_dlcAllDisabled) {
        write_dlc_load_with_disabled("[]");
    } else {
        SB disabled = {0};
        sb_append(&disabled, "[");
        for (int i = 0; i < g_dlcFileCount; ++i) {
            if (i) sb_append(&disabled, ", ");
            char *u = utf8_from_wide(g_dlcFiles[i]);
            sb_append(&disabled, "\"");
            sb_json_escape(&disabled, u);
            sb_append(&disabled, "\"");
            free(u);
        }
        sb_append(&disabled, "]");
        write_dlc_load_with_disabled(disabled.data ? disabled.data : "[]");
        sb_free(&disabled);
    }
    dlc_refresh_state();
}

static void apply_game_config(void)
{
    write_game_settings();
    write_dlc_load();
}

/* ------------------------------------------------------------------ */
/* Win32 UI                                                           */
/* ------------------------------------------------------------------ */

#define VW 1280
#define VH 720
#define VIEW_MODS 0
#define VIEW_SETTINGS 1
#define VIEW_PERF 2

#define C_BG              RGB(10, 16, 24)
#define C_PANEL           RGB(18, 26, 37)
#define C_CARD            RGB(25, 35, 47)
#define C_CARD_ON         RGB(30, 41, 49)
#define C_CARD_HOVER      RGB(34, 46, 60)
#define C_BORDER          RGB(43, 58, 74)
#define C_TEXT            RGB(233, 239, 245)
#define C_MUTED           RGB(143, 160, 178)
#define C_MUTED_DARK      RGB(90, 105, 120)
#define C_ACCENT          RGB(212, 169, 84)
#define C_ACCENT_DARK     RGB(140, 108, 45)
#define C_ACCENT_TEXT     RGB(28, 20, 8)
#define C_RED             RGB(228, 110, 100)
#define C_WARN            RGB(225, 168, 88)

enum {
    HIT_NONE = 0,
    HIT_SETTINGS = 100,
    HIT_HEADER_EXIT,
    HIT_PREV,
    HIT_NEXT,
    HIT_NEW,
    HIT_DEL,
    HIT_REFRESH,
    HIT_DISABLE_ALL,
    HIT_START,
    HIT_BACK,
    HIT_EXIT,
    HIT_LANG_ZH,
    HIT_LANG_EN,
    HIT_SCALE_100,
    HIT_SCALE_125,
    HIT_SCALE_150,
    HIT_LOWMEM,
    HIT_MORE,
    HIT_DLC_TOGGLE,
    HIT_ULTRA
};

typedef struct {
    RECT panel;
    RECT list;
    RECT settings;
    RECT headerExit;
    RECT prev;
    RECT next;
    RECT newp;
    RECT delp;
    RECT refresh;
    RECT disableAll;
    RECT start;
    RECT back;
    RECT exitp;
    RECT lang[2];
    RECT scale[3];
    RECT lowmem;
    RECT more;
    RECT dlcToggle;
    RECT ultra;
} Layout;

static Layout L;
static HWND g_hwnd = NULL;
static int g_view = VIEW_MODS;
static int g_winW = VW;
static int g_winH = VH;
static double g_scale = 1.0;
static int g_offX = 0;
static int g_offY = 0;
static HDC g_backDC = NULL;
static HBITMAP g_backBmp = NULL;
static HGDIOBJ g_backOldBmp = NULL;
static int g_backW = 0;
static int g_backH = 0;
static HFONT g_fontTitle = NULL;
static HFONT g_fontSub = NULL;
static HFONT g_fontRowTitle = NULL;
static HFONT g_fontRowSub = NULL;
static HFONT g_fontButton = NULL;
static HFONT g_fontSmall = NULL;
static HFONT g_fontBig = NULL;
static HFONT g_fontSection = NULL;
static HFONT g_fontBody = NULL;
static double g_fontScale = -1.0;
static BOOL g_fontsCreated = FALSE;
static wchar_t g_fontFace[128] = L"WenQuanYi Micro Hei";
static int g_scroll = 0;
static int g_maxScroll = 0;
static int g_pressedId = 0;
static BOOL g_listDown = FALSE;
static BOOL g_dragMoved = FALSE;
static int g_downRow = -1;
static int g_downX = 0;
static int g_downY = 0;
static int g_downScroll = 0;
static BOOL g_scrollDrag = FALSE;
static int g_thumbDragOffset = 0;
static RECT g_scrollTrack;
static RECT g_scrollThumb;
static BOOL g_scrollbarVisible = FALSE;

/* ------------------------------------------------------------------ */
/* layout and scaling                                                 */
/* ------------------------------------------------------------------ */

static int SS(int v)
{
    int r = (int)((double)v * g_scale + 0.5);
    return r < 0 ? r : r;
}

static RECT VR(int x, int y, int w, int h)
{
    RECT r;
    r.left = g_offX + SS(x);
    r.top = g_offY + SS(y);
    r.right = g_offX + SS(x + w);
    r.bottom = g_offY + SS(y + h);
    return r;
}

static void update_scroll_metrics(void)
{
    int innerTop = L.list.top + SS(8);
    int innerBottom = L.list.bottom - SS(8);
    int viewport = innerBottom - innerTop;
    int rowH = SS(64);
    int gap = SS(8);
    int pitch = rowH + gap;
    int content = g_modCount > 0 ? g_modCount * pitch - gap : 0;

    if (viewport < 0) viewport = 0;
    g_maxScroll = content > viewport ? content - viewport : 0;
    if (g_scroll < 0) g_scroll = 0;
    if (g_scroll > g_maxScroll) g_scroll = g_maxScroll;

    g_scrollbarVisible = FALSE;
    SetRectEmpty(&g_scrollTrack);
    SetRectEmpty(&g_scrollThumb);
    if (content > viewport && viewport > 0) {
        int trackW = SS(6);
        if (trackW < 2) trackW = 2;
        int trackX = L.list.right - SS(16);
        if (trackX < L.list.left + SS(8)) trackX = L.list.left + SS(8);
        g_scrollTrack.left = trackX;
        g_scrollTrack.right = trackX + trackW;
        g_scrollTrack.top = innerTop;
        g_scrollTrack.bottom = innerBottom;

        int th = (int)((long long)viewport * viewport / (content > 0 ? content : 1));
        if (th < SS(40)) th = SS(40);
        if (th > viewport) th = viewport;
        int ty = innerTop;
        if (g_maxScroll > 0)
            ty += (int)((long long)(viewport - th) * g_scroll / g_maxScroll);
        g_scrollThumb.left = g_scrollTrack.left;
        g_scrollThumb.right = g_scrollTrack.right;
        g_scrollThumb.top = ty;
        g_scrollThumb.bottom = ty + th;
        g_scrollbarVisible = TRUE;
    }
}

static void compute_layout(void)
{
    RECT cr;
    if (g_hwnd) GetClientRect(g_hwnd, &cr);
    else { cr.left = 0; cr.top = 0; cr.right = VW; cr.bottom = VH; }
    g_winW = cr.right - cr.left;
    g_winH = cr.bottom - cr.top;
    if (g_winW < 1 || g_winH < 1) {
        g_winW = VW; g_winH = VH;
    }
    double sx = (double)g_winW / (double)VW;
    double sy = (double)g_winH / (double)VH;
    g_scale = sx < sy ? sx : sy;
    if (g_scale < 0.25) g_scale = 0.25;
    g_offX = (int)((g_winW - VW * g_scale) / 2.0);
    g_offY = (int)((g_winH - VH * g_scale) / 2.0);
    if (g_offX < 0) g_offX = 0;
    if (g_offY < 0) g_offY = 0;

    L.panel = VR(200, 86, 880, 548);
    L.list = VR(40, 160, 1200, 466);
    L.settings = VR(1128, 24, 104, 48);
    L.headerExit = VR(1016, 24, 96, 48);
    L.prev = VR(160, 108, 44, 44);
    L.next = VR(420, 108, 44, 44);
    L.newp = VR(474, 108, 96, 44);
    L.delp = VR(580, 108, 80, 44);
    L.refresh = VR(40, 640, 112, 52);
    L.disableAll = VR(164, 640, 144, 52);
    L.start = VR(972, 632, 260, 68);
    L.back = VR(246, 552, 160, 52);
    L.exitp = VR(880, 552, 180, 52);
    L.lang[0] = VR(500, 198, 200, 50);
    L.lang[1] = VR(716, 198, 160, 50);
    L.scale[0] = VR(500, 288, 120, 50);
    L.scale[1] = VR(632, 288, 120, 50);
    L.scale[2] = VR(764, 288, 120, 50);
    L.lowmem = VR(500, 426, 250, 52);
    L.more = VR(628, 552, 232, 52);
    L.dlcToggle = VR(500, 198, 380, 50);
    L.ultra = VR(500, 348, 380, 50);
    update_scroll_metrics();
}

/* ------------------------------------------------------------------ */
/* fonts and drawing helpers                                          */
/* ------------------------------------------------------------------ */

static HFONT make_ui_font(int px, int weight)
{
    int h = SS(px);
    if (h < 1) h = 1;
    return CreateFontW(-h, 0, 0, 0, weight, FALSE, FALSE, FALSE,
                       DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                       CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, g_fontFace);
}

static void destroy_fonts(void)
{
    if (g_fontTitle) DeleteObject(g_fontTitle);
    if (g_fontSub) DeleteObject(g_fontSub);
    if (g_fontRowTitle) DeleteObject(g_fontRowTitle);
    if (g_fontRowSub) DeleteObject(g_fontRowSub);
    if (g_fontButton) DeleteObject(g_fontButton);
    if (g_fontSmall) DeleteObject(g_fontSmall);
    if (g_fontBig) DeleteObject(g_fontBig);
    if (g_fontSection) DeleteObject(g_fontSection);
    if (g_fontBody) DeleteObject(g_fontBody);
    g_fontTitle = g_fontSub = g_fontRowTitle = g_fontRowSub = NULL;
    g_fontButton = g_fontSmall = g_fontBig = g_fontSection = g_fontBody = NULL;
}

static void ensure_fonts(void)
{
    if (g_fontsCreated && fabs(g_scale - g_fontScale) < 0.001) return;
    destroy_fonts();
    g_fontTitle = make_ui_font(34, FW_BOLD);
    g_fontSub = make_ui_font(16, FW_NORMAL);
    g_fontRowTitle = make_ui_font(20, FW_NORMAL);
    g_fontRowSub = make_ui_font(14, FW_NORMAL);
    g_fontButton = make_ui_font(19, FW_NORMAL);
    g_fontSmall = make_ui_font(14, FW_NORMAL);
    g_fontBig = make_ui_font(26, FW_BOLD);
    g_fontSection = make_ui_font(20, FW_BOLD);
    g_fontBody = make_ui_font(16, FW_NORMAL);
    g_fontScale = g_scale;
    g_fontsCreated = TRUE;
}

static void load_font(void)
{
    wchar_t p[PATH_CAP];
    join_path(p, ARRAY_LEN(p), g_exeDir, L"wqy-microhei.ttc");
    if (AddFontResourceExW(p, FR_PRIVATE, 0) > 0) {
        wcscpy(g_fontFace, L"WenQuanYi Micro Hei");
        return;
    }
    join_path(p, ARRAY_LEN(p), g_exeDir, L"assets\\wqy-microhei.ttc");
    if (AddFontResourceExW(p, FR_PRIVATE, 0) > 0) {
        wcscpy(g_fontFace, L"WenQuanYi Micro Hei");
        return;
    }
    join_path(p, ARRAY_LEN(p), g_exeDir, L"fonts\\wqy-microhei.ttc");
    if (AddFontResourceExW(p, FR_PRIVATE, 0) > 0) {
        wcscpy(g_fontFace, L"WenQuanYi Micro Hei");
        return;
    }
    wcscpy(g_fontFace, L"Microsoft YaHei");
}

static void fill_rect(HDC dc, RECT rc, COLORREF color)
{
    HBRUSH br = CreateSolidBrush(color);
    FillRect(dc, &rc, br);
    DeleteObject(br);
}

static void draw_round_rect(HDC dc, RECT rc, int radius, COLORREF fill,
                            COLORREF border, int borderW)
{
    if (radius < 1) radius = 1;
    if (borderW < 1) borderW = 1;
    HBRUSH br = CreateSolidBrush(fill);
    HPEN pen = CreatePen(PS_SOLID, borderW, border);
    HGDIOBJ oldBr = SelectObject(dc, br);
    HGDIOBJ oldPen = SelectObject(dc, pen);
    RoundRect(dc, rc.left, rc.top, rc.right, rc.bottom, radius * 2, radius * 2);
    SelectObject(dc, oldPen);
    SelectObject(dc, oldBr);
    DeleteObject(br);
    DeleteObject(pen);
}

static void draw_text(HDC dc, const wchar_t *text, RECT rc, HFONT font,
                      COLORREF color, UINT flags)
{
    HFONT oldFont = (HFONT)SelectObject(dc, font);
    int oldBk = SetBkMode(dc, TRANSPARENT);
    COLORREF oldColor = SetTextColor(dc, color);
    DrawTextW(dc, text, -1, &rc, flags | DT_NOPREFIX);
    SetTextColor(dc, oldColor);
    SetBkMode(dc, oldBk);
    SelectObject(dc, oldFont);
}

static void draw_button(HDC dc, RECT rc, const wchar_t *label, HFONT font,
                        BOOL primary, BOOL disabled, BOOL pressed, BOOL selected)
{
    if (selected) primary = TRUE;
    COLORREF fill, border, textColor;
    if (disabled) {
        fill = C_PANEL;
        border = C_BORDER;
        textColor = C_MUTED_DARK;
    } else if (primary) {
        fill = pressed ? C_ACCENT_DARK : C_ACCENT;
        border = C_ACCENT;
        textColor = C_ACCENT_TEXT;
    } else {
        fill = pressed ? C_CARD_HOVER : C_CARD;
        border = C_BORDER;
        textColor = C_TEXT;
    }
    int radius = SS(12);
    if (radius < 2) radius = 2;
    int bw = SS(1);
    if (bw < 1) bw = 1;
    draw_round_rect(dc, rc, radius, fill, border, bw);
    RECT tr = rc;
    tr.left += SS(10);
    tr.right -= SS(10);
    draw_text(dc, label, tr, font, textColor,
              DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);
}

static void draw_checkbox(HDC dc, int x, int y, int size, BOOL on, BOOL pressed)
{
    RECT rc = { x, y, x + size, y + size };
    COLORREF fill = on ? C_ACCENT : (pressed ? C_CARD_HOVER : RGB(14, 22, 31));
    COLORREF border = on ? C_ACCENT : C_BORDER;
    int radius = SS(6);
    if (radius < 2) radius = 2;
    draw_round_rect(dc, rc, radius, fill, border, 1);
    if (on) {
        int penW = SS(3);
        if (penW < 2) penW = 2;
        HPEN pen = CreatePen(PS_SOLID, penW, C_ACCENT_TEXT);
        HGDIOBJ oldPen = SelectObject(dc, pen);
        MoveToEx(dc, x + (int)(size * 0.22), y + (int)(size * 0.52), NULL);
        LineTo(dc, x + (int)(size * 0.42), y + (int)(size * 0.72));
        LineTo(dc, x + (int)(size * 0.78), y + (int)(size * 0.28));
        SelectObject(dc, oldPen);
        DeleteObject(pen);
    }
}

static BOOL scrollbar_hit_area(POINT pt)
{
    if (!g_scrollbarVisible) return FALSE;
    RECT rc;
    rc.left = L.list.right - SS(28);
    rc.right = L.list.right;
    rc.top = L.list.top + SS(4);
    rc.bottom = L.list.bottom - SS(4);
    return PtInRect(&rc, pt) != 0;
}

/* ------------------------------------------------------------------ */
/* drawing the views                                                  */
/* ------------------------------------------------------------------ */

static void draw_header(HDC dc)
{
    RECT tr = VR(48, 12, 760, 46);
    RECT sr = VR(50, 58, 760, 24);
    draw_text(dc, L"钢铁雄心 IV", tr, g_fontTitle, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    draw_text(dc, L"MOD 管理器 · 1.20.2", sr, g_fontSub, C_MUTED,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    draw_button(dc, L.headerExit, L"退出", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_HEADER_EXIT, FALSE);
    draw_button(dc, L.settings, L"设置", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_SETTINGS, FALSE);
    RECT line = VR(40, 94, 1200, 1);
    fill_rect(dc, line, C_BORDER);
}

static void draw_profile_bar(HDC dc)
{
    RECT lr = VR(48, 108, 104, 44);
    draw_text(dc, L"配置方案", lr, g_fontSmall, C_MUTED,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    BOOL prevEn = g_cfg.activeProfile > 0;
    BOOL nextEn = g_cfg.activeProfile + 1 < g_cfg.profileCount;
    BOOL newEn = g_cfg.profileCount < MAX_PROFILES;
    BOOL delEn = g_cfg.profileCount > 1;

    draw_button(dc, L.prev, L"<", g_fontButton, FALSE, !prevEn,
                g_pressedId == HIT_PREV, FALSE);
    draw_button(dc, L.next, L">", g_fontButton, FALSE, !nextEn,
                g_pressedId == HIT_NEXT, FALSE);
    draw_button(dc, L.newp, L"新建", g_fontButton, FALSE, !newEn,
                g_pressedId == HIT_NEW, FALSE);
    draw_button(dc, L.delp, L"删除", g_fontButton, FALSE, !delEn,
                g_pressedId == HIT_DEL, FALSE);

    wchar_t name[64];
    if (g_cfg.activeProfile == 0) wcscpy(name, L"默认");
    else _snwprintf(name, ARRAY_LEN(name), L"方案 %d", g_cfg.activeProfile);
    name[ARRAY_LEN(name) - 1] = 0;
    RECT nr = VR(208, 108, 200, 44);
    draw_text(dc, name, nr, g_fontButton, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);

    int enabled = 0;
    for (int i = 0; i < g_modCount; ++i) if (g_mods[i].enabled) enabled++;
    wchar_t count[64];
    _snwprintf(count, ARRAY_LEN(count), L"已启用 %d / %d", enabled, g_modCount);
    count[ARRAY_LEN(count) - 1] = 0;
    RECT cr = VR(860, 108, 372, 44);
    draw_text(dc, count, cr, g_fontSmall, C_MUTED,
              DT_RIGHT | DT_VCENTER | DT_SINGLELINE);
}

static void draw_mod_row(HDC dc, int idx)
{
    int rowH = SS(64);
    int gap = SS(8);
    int pitch = rowH + gap;
    int innerTop = L.list.top + SS(8);
    int top = innerTop - g_scroll + idx * pitch;
    if (top > L.list.bottom || top + rowH < L.list.top) return;

    int left = L.list.left + SS(8);
    int right = L.list.right - SS(28);
    RECT rc = { left, top, right, top + rowH };
    ModInfo *m = &g_mods[idx];
    BOOL pressed = (g_listDown && g_downRow == idx && !g_dragMoved);

    COLORREF fill = pressed ? C_CARD_HOVER : (m->enabled ? C_CARD_ON : C_CARD);
    COLORREF border = m->enabled ? C_ACCENT : C_BORDER;
    int radius = SS(10);
    if (radius < 2) radius = 2;
    draw_round_rect(dc, rc, radius, fill, border, SS(1) < 1 ? 1 : SS(1));

    int box = SS(26);
    int bx = left + SS(18);
    int by = top + (rowH - box) / 2;
    draw_checkbox(dc, bx, by, box, m->enabled, pressed);

    int tx = bx + box + SS(18);
    RECT nr = { tx, top + SS(8), right - SS(18), top + SS(8) + SS(28) };
    const wchar_t *name = m->name[0] ? m->name : L"未命名 MOD";
    draw_text(dc, name, nr, g_fontRowTitle, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);

    wchar_t detail[1024];
    _snwprintf(detail, ARRAY_LEN(detail), L"版本 %ls · 适配 %ls",
               m->version[0] ? m->version : L"未知",
               m->supported[0] ? m->supported : L"未标注");
    detail[ARRAY_LEN(detail) - 1] = 0;
    if (m->depCount > 0) {
        wchar_t extra[96];
        _snwprintf(extra, ARRAY_LEN(extra), L" · 前置 %d", m->depCount);
        extra[ARRAY_LEN(extra) - 1] = 0;
        wcsncat(detail, extra, ARRAY_LEN(detail) - wcslen(detail) - 1);
    }
    if (!m->folderOk) {
        const wchar_t *extra = L" · 文件夹缺失";
        wcsncat(detail, extra, ARRAY_LEN(detail) - wcslen(detail) - 1);
    }
    COLORREF detailColor = !m->folderOk ? C_RED :
                           ((!m->versionOk || m->depCount > 0) ? C_WARN : C_MUTED);
    RECT dr = { tx, top + SS(36), right - SS(18), top + SS(36) + SS(22) };
    draw_text(dc, detail, dr, g_fontRowSub, detailColor,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);
}

static void draw_mod_list(HDC dc)
{
    int radius = SS(14);
    if (radius < 2) radius = 2;
    draw_round_rect(dc, L.list, radius, C_PANEL, C_BORDER,
                    SS(1) < 1 ? 1 : SS(1));

    int saved = SaveDC(dc);
    IntersectClipRect(dc, L.list.left + SS(8), L.list.top + SS(8),
                      L.list.right - SS(8), L.list.bottom - SS(8));
    if (g_modCount == 0) {
        RECT r1 = VR(60, 250, 1160, 60);
        RECT r2 = VR(60, 315, 1160, 30);
        RECT r3 = VR(60, 355, 1160, 30);
        draw_text(dc, L"没有找到 MOD", r1, g_fontBig, C_TEXT,
                  DT_CENTER | DT_VCENTER | DT_SINGLELINE);
        draw_text(dc, L"请将 .mod 文件和同名文件夹放到 MOD 目录：", r2,
                  g_fontBody, C_MUTED, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
        draw_text(dc, g_modDir, r3, g_fontSmall, C_MUTED,
                  DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);
        RECT r4 = VR(60, 395, 1160, 30);
        draw_text(dc, L"然后点击下方“刷新”。", r4, g_fontBody, C_MUTED,
                  DT_CENTER | DT_VCENTER | DT_SINGLELINE);
    } else {
        for (int i = 0; i < g_modCount; ++i) draw_mod_row(dc, i);
    }
    RestoreDC(dc, saved);

    if (g_scrollbarVisible) {
        fill_rect(dc, g_scrollTrack, RGB(14, 22, 31));
        fill_rect(dc, g_scrollThumb, g_scrollDrag ? C_ACCENT : C_BORDER);
    }
}

static void draw_footer(HDC dc)
{
    wchar_t info[PATH_CAP + 64];
    BOOL ok = game_dir_valid(g_cfg.gameDir);
    if (ok) {
        _snwprintf(info, ARRAY_LEN(info), L"游戏目录：%ls", g_cfg.gameDir);
    } else {
        wcscpy(info, L"未找到 hoi4.exe，请检查游戏安装");
    }
    info[ARRAY_LEN(info) - 1] = 0;
    RECT ir = VR(328, 640, 620, 52);
    draw_text(dc, info, ir, g_fontSmall, ok ? C_MUTED : C_RED,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);

    draw_button(dc, L.refresh, L"刷新", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_REFRESH, FALSE);
    draw_button(dc, L.disableAll, L"全部禁用", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_DISABLE_ALL, FALSE);
    draw_button(dc, L.start, L"开始游戏", g_fontBig, TRUE, FALSE,
                g_pressedId == HIT_START, FALSE);
}

static void draw_mods_view(HDC dc)
{
    draw_header(dc);
    draw_profile_bar(dc);
    draw_mod_list(dc);
    draw_footer(dc);
}

static void draw_settings_view(HDC dc)
{
    int radius = SS(18);
    if (radius < 2) radius = 2;
    draw_round_rect(dc, L.panel, radius, C_PANEL, C_BORDER,
                    SS(1) < 1 ? 1 : SS(1));

    RECT tr = VR(244, 106, 400, 46);
    draw_text(dc, L"设置", tr, g_fontTitle, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    RECT dr = VR(246, 158, 780, 26);
    draw_text(dc, L"以下选项会立即写入游戏配置，下一次启动游戏时生效。", dr,
              g_fontSmall, C_MUTED, DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    RECT ll = VR(246, 206, 220, 40);
    draw_text(dc, L"游戏语言", ll, g_fontSection, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    BOOL zhSel = (wcscmp(g_cfg.language, L"l_simp_chinese") == 0);
    BOOL enSel = (wcscmp(g_cfg.language, L"l_english") == 0);
    draw_button(dc, L.lang[0], L"简体中文", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_LANG_ZH, zhSel);
    draw_button(dc, L.lang[1], L"English", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_LANG_EN, enSel);

    RECT sl = VR(246, 296, 220, 40);
    draw_text(dc, L"界面缩放", sl, g_fontSection, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    BOOL s100 = fabs(g_cfg.guiScale - 1.0) < 0.01;
    BOOL s125 = fabs(g_cfg.guiScale - 1.25) < 0.01;
    BOOL s150 = fabs(g_cfg.guiScale - 1.5) < 0.01;
    draw_button(dc, L.scale[0], L"100%", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_SCALE_100, s100);
    draw_button(dc, L.scale[1], L"125%", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_SCALE_125, s125);
    draw_button(dc, L.scale[2], L"150%", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_SCALE_150, s150);

    RECT h1 = VR(246, 356, 780, 28);
    draw_text(dc, L"手机小屏建议 150%；若界面遮挡地图，可降到 125% 或 100%。",
              h1, g_fontBody, C_MUTED,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    RECT h2 = VR(246, 390, 780, 28);
    draw_text(dc, L"游戏语言会写入用户目录的 settings.txt。", h2,
              g_fontBody, C_MUTED,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    RECT ml = VR(246, 426, 220, 40);
    draw_text(dc, L"低内存模式", ml, g_fontSection, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    draw_button(dc, L.lowmem,
                g_cfg.lowMemory ? L"开启（低画质）" : L"关闭",
                g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_LOWMEM, g_cfg.lowMemory);
    RECT mh = VR(246, 482, 780, 52);
    draw_text(dc, L"开启后降低纹理质量、抗锯齿、阴影、天气/反射和地图全分辨率等，以换取更低内存；下次启动生效。12GB 手机建议开启。",
              mh, g_fontSmall, C_MUTED, DT_LEFT | DT_TOP | DT_WORDBREAK);

    draw_button(dc, L.more, L"性能与 DLC", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_MORE, FALSE);

    draw_button(dc, L.back, L"返回", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_BACK, FALSE);
    draw_button(dc, L.exitp, L"退出启动器", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_EXIT, FALSE);
}

static void draw_perf_view(HDC dc)
{
    int radius = SS(18);
    if (radius < 2) radius = 2;
    draw_round_rect(dc, L.panel, radius, C_PANEL, C_BORDER,
                    SS(1) < 1 ? 1 : SS(1));

    RECT tr = VR(244, 106, 500, 46);
    draw_text(dc, L"性能与 DLC", tr, g_fontTitle, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    RECT dr = VR(246, 158, 780, 26);
    draw_text(dc, L"预设和 DLC 开关会写入游戏配置，下次启动游戏时生效。",
              dr, g_fontSmall, C_MUTED, DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    RECT dl = VR(246, 206, 220, 40);
    draw_text(dc, L"DLC 总开关", dl, g_fontSection, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    draw_button(dc, L.dlcToggle,
                g_dlcFileCount == 0 ? L"未找到可关闭 DLC"
                        : (g_dlcAllDisabled ? L"启用全部可关闭 DLC" : L"关闭全部可关闭 DLC"),
                g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_DLC_TOGGLE, g_dlcAllDisabled);

    wchar_t dlcStatus[256];
    if (g_dlcFileCount == 0) {
        wcsncpy(dlcStatus, L"没有发现 dlc/*.dlc 元数据文件。", ARRAY_LEN(dlcStatus) - 1);
    } else {
        _snwprintf(dlcStatus, ARRAY_LEN(dlcStatus),
                   L"当前已关闭 %d / %d 个可关闭 DLC；integrated_dlc 内容不受此开关影响。",
                   g_dlcDisabledCount, g_dlcFileCount);
    }
    dlcStatus[ARRAY_LEN(dlcStatus) - 1] = 0;
    RECT dsr = VR(246, 262, 780, 28);
    draw_text(dc, dlcStatus, dsr, g_fontBody, C_MUTED,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);

    RECT dh = VR(246, 296, 780, 54);
    draw_text(dc, L"切换后需重新启动游戏才会生效；只会处理游戏 dlc 目录下带 .dlc 元数据的项目。",
              dh, g_fontSmall, C_MUTED, DT_LEFT | DT_TOP | DT_WORDBREAK);

    RECT ul = VR(246, 364, 240, 40);
    draw_text(dc, L"超低性能模式", ul, g_fontSection, C_TEXT,
              DT_LEFT | DT_VCENTER | DT_SINGLELINE);
    draw_button(dc, L.ultra,
                g_cfg.ultraLow ? L"关闭超低模式" : L"开启（45 FPS）",
                g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_ULTRA, g_cfg.ultraLow);

    RECT uh = VR(246, 418, 780, 92);
    draw_text(dc, L"开启后关闭所有地图绘制项，仅保留河流和天气；分辨率、界面缩放和贴图清晰度不变；DXVK 帧率上限 45。\n注意：地图会几乎全部变黑，仅适合性能测试或应急。关闭后会恢复开启前的绘制设置。",
              uh, g_fontSmall, C_MUTED, DT_LEFT | DT_TOP | DT_WORDBREAK);

    draw_button(dc, L.back, L"返回", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_BACK, FALSE);
    draw_button(dc, L.exitp, L"退出启动器", g_fontButton, FALSE, FALSE,
                g_pressedId == HIT_EXIT, FALSE);
}

static void paint_all(HDC dc)
{
    RECT full = { 0, 0, g_winW, g_winH };
    fill_rect(dc, full, C_BG);
    if (g_view == VIEW_PERF) draw_perf_view(dc);
    else if (g_view == VIEW_SETTINGS) draw_settings_view(dc);
    else draw_mods_view(dc);
}

/* ------------------------------------------------------------------ */
/* window input                                                       */
/* ------------------------------------------------------------------ */

static BOOL button_enabled(int id)
{
    switch (id) {
    case HIT_PREV: return g_cfg.activeProfile > 0;
    case HIT_NEXT: return g_cfg.activeProfile + 1 < g_cfg.profileCount;
    case HIT_NEW: return g_cfg.profileCount < MAX_PROFILES;
    case HIT_DEL: return g_cfg.profileCount > 1;
    default: return TRUE;
    }
}

static int hit_button(POINT pt)
{
    if (g_view == VIEW_SETTINGS) {
        if (PtInRect(&L.back, pt)) return HIT_BACK;
        if (PtInRect(&L.exitp, pt)) return HIT_EXIT;
        if (PtInRect(&L.lang[0], pt)) return HIT_LANG_ZH;
        if (PtInRect(&L.lang[1], pt)) return HIT_LANG_EN;
        if (PtInRect(&L.scale[0], pt)) return HIT_SCALE_100;
        if (PtInRect(&L.scale[1], pt)) return HIT_SCALE_125;
        if (PtInRect(&L.scale[2], pt)) return HIT_SCALE_150;
        if (PtInRect(&L.lowmem, pt)) return HIT_LOWMEM;
        if (PtInRect(&L.more, pt)) return HIT_MORE;
        return HIT_NONE;
    }
    if (g_view == VIEW_PERF) {
        if (PtInRect(&L.back, pt)) return HIT_BACK;
        if (PtInRect(&L.exitp, pt)) return HIT_EXIT;
        if (PtInRect(&L.dlcToggle, pt)) return HIT_DLC_TOGGLE;
        if (PtInRect(&L.ultra, pt)) return HIT_ULTRA;
        return HIT_NONE;
    }
    if (PtInRect(&L.headerExit, pt)) return HIT_HEADER_EXIT;
    if (PtInRect(&L.settings, pt)) return HIT_SETTINGS;
    if (PtInRect(&L.prev, pt)) return HIT_PREV;
    if (PtInRect(&L.next, pt)) return HIT_NEXT;
    if (PtInRect(&L.newp, pt)) return HIT_NEW;
    if (PtInRect(&L.delp, pt)) return HIT_DEL;
    if (PtInRect(&L.refresh, pt)) return HIT_REFRESH;
    if (PtInRect(&L.disableAll, pt)) return HIT_DISABLE_ALL;
    if (PtInRect(&L.start, pt)) return HIT_START;
    return HIT_NONE;
}

static int mod_index_at(POINT pt)
{
    if (!PtInRect(&L.list, pt)) return -1;
    if (scrollbar_hit_area(pt)) return -1;
    int rowH = SS(64);
    int gap = SS(8);
    int pitch = rowH + gap;
    int innerTop = L.list.top + SS(8);
    int innerBottom = L.list.bottom - SS(8);
    if (pt.y < innerTop || pt.y >= innerBottom) return -1;
    int contentY = pt.y - innerTop + g_scroll;
    if (contentY < 0) return -1;
    int idx = contentY / pitch;
    if (idx < 0 || idx >= g_modCount) return -1;
    int rowTop = innerTop - g_scroll + idx * pitch;
    if (pt.y < rowTop + SS(2) || pt.y > rowTop + rowH - SS(2)) return -1;
    if (pt.x < L.list.left + SS(8) || pt.x > L.list.right - SS(28)) return -1;
    return idx;
}

static void toggle_mod(int idx)
{
    if (idx < 0 || idx >= g_modCount) return;
    g_mods[idx].enabled = !g_mods[idx].enabled;
    config_update_current();
    apply_game_config();
    InvalidateRect(g_hwnd, NULL, FALSE);
}

static void set_game_language(const wchar_t *lang)
{
    if (wcscmp(g_cfg.language, lang) == 0) return;
    wcsncpy(g_cfg.language, lang, ARRAY_LEN(g_cfg.language) - 1);
    g_cfg.language[ARRAY_LEN(g_cfg.language) - 1] = 0;
    config_save();
    apply_game_config();
    InvalidateRect(g_hwnd, NULL, FALSE);
}

static void set_gui_scale(double scale)
{
    if (fabs(g_cfg.guiScale - scale) < 0.001) return;
    g_cfg.guiScale = scale;
    config_save();
    apply_game_config();
    InvalidateRect(g_hwnd, NULL, FALSE);
}

static void set_low_memory(int on)
{
    on = on ? 1 : 0;
    if (g_cfg.lowMemory == on) return;
    g_cfg.lowMemory = on;
    config_save();
    apply_game_config();
    InvalidateRect(g_hwnd, NULL, FALSE);
}

static void backup_settings_before_ultra(void)
{
    if (GetFileAttributesW(g_ultraBackupPath) != INVALID_FILE_ATTRIBUTES) return;
    if (GetFileAttributesW(g_settingsPath) == INVALID_FILE_ATTRIBUTES) return;
    CopyFileW(g_settingsPath, g_ultraBackupPath, FALSE);
}

static void restore_settings_after_ultra(void)
{
    if (GetFileAttributesW(g_ultraBackupPath) == INVALID_FILE_ATTRIBUTES) return;
    if (CopyFileW(g_ultraBackupPath, g_settingsPath, FALSE)) {
        DeleteFileW(g_ultraBackupPath);
    }
}

static void set_ultra_low(int on)
{
    on = on ? 1 : 0;
    if (g_cfg.ultraLow == on) return;
    if (on) {
        backup_settings_before_ultra();
        g_cfg.ultraLow = 1;
    } else {
        restore_settings_after_ultra();
        g_cfg.ultraLow = 0;
    }
    config_save();
    apply_game_config();
    InvalidateRect(g_hwnd, NULL, FALSE);
}

static void begin_scroll_drag(POINT pt)
{
    update_scroll_metrics();
    if (!g_scrollbarVisible) return;
    int trackH = g_scrollTrack.bottom - g_scrollTrack.top;
    int thumbH = g_scrollThumb.bottom - g_scrollThumb.top;
    int range = trackH - thumbH;
    if (range <= 0) return;
    if (PtInRect(&g_scrollThumb, pt)) {
        g_thumbDragOffset = pt.y - g_scrollThumb.top;
    } else {
        g_thumbDragOffset = thumbH / 2;
        int ty = pt.y - g_thumbDragOffset;
        if (ty < g_scrollTrack.top) ty = g_scrollTrack.top;
        if (ty > g_scrollTrack.bottom - thumbH) ty = g_scrollTrack.bottom - thumbH;
        g_scroll = (int)((long long)(ty - g_scrollTrack.top) * g_maxScroll / range);
        update_scroll_metrics();
    }
    g_scrollDrag = TRUE;
    SetCapture(g_hwnd);
    InvalidateRect(g_hwnd, NULL, FALSE);
}

static void drag_scroll_to(int y)
{
    update_scroll_metrics();
    if (!g_scrollbarVisible) return;
    int trackH = g_scrollTrack.bottom - g_scrollTrack.top;
    int thumbH = g_scrollThumb.bottom - g_scrollThumb.top;
    int range = trackH - thumbH;
    if (range <= 0) return;
    int ty = y - g_thumbDragOffset;
    if (ty < g_scrollTrack.top) ty = g_scrollTrack.top;
    if (ty > g_scrollTrack.bottom - thumbH) ty = g_scrollTrack.bottom - thumbH;
    g_scroll = (int)((long long)(ty - g_scrollTrack.top) * g_maxScroll / range);
    if (g_scroll < 0) g_scroll = 0;
    if (g_scroll > g_maxScroll) g_scroll = g_maxScroll;
    update_scroll_metrics();
    InvalidateRect(g_hwnd, NULL, FALSE);
}

static void launch_game(void)
{
    ReleaseCapture();
    g_pressedId = 0;
    g_listDown = 0;

    if (!game_dir_valid(g_cfg.gameDir)) {
        wchar_t detected[PATH_CAP];
        if (detect_game_dir(detected, ARRAY_LEN(detected))) {
            wcsncpy(g_cfg.gameDir, detected, ARRAY_LEN(g_cfg.gameDir) - 1);
            g_cfg.gameDir[ARRAY_LEN(g_cfg.gameDir) - 1] = 0;
        }
    }
    if (!game_dir_valid(g_cfg.gameDir)) {
        MessageBoxW(g_hwnd,
                    L"没有找到 hoi4.exe。\n\n请确认游戏已经导入，或检查启动器的游戏目录配置。",
                    L"HOI4 启动器", MB_ICONERROR | MB_OK);
        return;
    }

    config_build_current_enabled();
    config_save();
    apply_game_config();

    wchar_t exe[PATH_CAP];
    join_path(exe, ARRAY_LEN(exe), g_cfg.gameDir, L"hoi4.exe");
    wchar_t cmd[PATH_CAP + 128];
    _snwprintf(cmd, ARRAY_LEN(cmd), L"\"%ls\" -gdpr-compliant", exe);
    cmd[ARRAY_LEN(cmd) - 1] = 0;

    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    memset(&si, 0, sizeof(si));
    memset(&pi, 0, sizeof(pi));
    si.cb = sizeof(si);

    /* DXVK 2.4.1 supports dxgi.maxFrameRate.  Use a temporary launcher-side
     * config only for this process so the normal game configuration is not
     * overwritten, and restore any pre-existing DXVK_CONFIG_FILE afterwards. */
    BOOL ultraFps = FALSE;
    wchar_t *savedDxvkFile = NULL;
    if (g_cfg.ultraLow) {
        const char *fpsConfig = "dxgi.maxFrameRate = 45\r\n";
        if (write_file_atomic(g_ultraDxvkPath, fpsConfig, (DWORD)strlen(fpsConfig))) {
            DWORD need = GetEnvironmentVariableW(L"DXVK_CONFIG_FILE", NULL, 0);
            if (need > 0) {
                savedDxvkFile = (wchar_t *)xmalloc((size_t)need * sizeof(wchar_t));
                if (GetEnvironmentVariableW(L"DXVK_CONFIG_FILE", savedDxvkFile, need) == 0) {
                    free(savedDxvkFile);
                    savedDxvkFile = NULL;
                }
            }
            if (SetEnvironmentVariableW(L"DXVK_CONFIG_FILE", g_ultraDxvkPath)) {
                ultraFps = TRUE;
            } else {
                free(savedDxvkFile);
                savedDxvkFile = NULL;
            }
        }
    }

    BOOL created = CreateProcessW(exe, cmd, NULL, NULL, FALSE, 0, NULL,
                                  g_cfg.gameDir, &si, &pi);
    DWORD err = created ? 0 : GetLastError();
    if (ultraFps) {
        SetEnvironmentVariableW(L"DXVK_CONFIG_FILE", savedDxvkFile);
        free(savedDxvkFile);
    }
    if (!created) {
        wchar_t msg[PATH_CAP];
        _snwprintf(msg, ARRAY_LEN(msg), L"无法启动 hoi4.exe（错误 %lu）。", (unsigned long)err);
        msg[ARRAY_LEN(msg) - 1] = 0;
        MessageBoxW(g_hwnd, msg, L"HOI4 启动器", MB_ICONERROR | MB_OK);
        return;
    }

    ShowWindow(g_hwnd, SW_HIDE);
    WaitForSingleObject(pi.hProcess, INFINITE);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    ShowWindow(g_hwnd, SW_SHOW);
    SetForegroundWindow(g_hwnd);
    InvalidateRect(g_hwnd, NULL, TRUE);
}

static void on_button(int id)
{
    switch (id) {
    case HIT_SETTINGS:
        g_view = VIEW_SETTINGS;
        g_pressedId = 0;
        InvalidateRect(g_hwnd, NULL, FALSE);
        break;
    case HIT_HEADER_EXIT:
    case HIT_EXIT:
        PostMessageW(g_hwnd, WM_CLOSE, 0, 0);
        break;
    case HIT_BACK:
        g_view = (g_view == VIEW_PERF) ? VIEW_SETTINGS : VIEW_MODS;
        g_pressedId = 0;
        InvalidateRect(g_hwnd, NULL, FALSE);
        break;
    case HIT_MORE:
        g_view = VIEW_PERF;
        g_pressedId = 0;
        InvalidateRect(g_hwnd, NULL, FALSE);
        break;
    case HIT_DLC_TOGGLE:
        toggle_all_dlc();
        g_pressedId = 0;
        InvalidateRect(g_hwnd, NULL, FALSE);
        break;
    case HIT_ULTRA:
        set_ultra_low(!g_cfg.ultraLow);
        g_pressedId = 0;
        InvalidateRect(g_hwnd, NULL, FALSE);
        break;
    case HIT_PREV:
        if (g_cfg.activeProfile > 0) {
            config_build_current_enabled();
            g_cfg.activeProfile--;
            config_apply_current();
            apply_game_config();
            config_save();
            InvalidateRect(g_hwnd, NULL, FALSE);
        }
        break;
    case HIT_NEXT:
        if (g_cfg.activeProfile + 1 < g_cfg.profileCount) {
            config_build_current_enabled();
            g_cfg.activeProfile++;
            config_apply_current();
            apply_game_config();
            config_save();
            InvalidateRect(g_hwnd, NULL, FALSE);
        }
        break;
    case HIT_NEW:
        if (g_cfg.profileCount < MAX_PROFILES) {
            config_build_current_enabled();
            config_set_profile(g_cfg.profileCount,
                               g_cfg.profileEnabled[g_cfg.activeProfile]);
            g_cfg.profileCount++;
            g_cfg.activeProfile = g_cfg.profileCount - 1;
            config_apply_current();
            apply_game_config();
            config_save();
            InvalidateRect(g_hwnd, NULL, FALSE);
        }
        break;
    case HIT_DEL:
        if (g_cfg.profileCount > 1) {
            int oldCount = g_cfg.profileCount;
            if (g_cfg.activeProfile < oldCount - 1) {
                free(g_cfg.profileEnabled[g_cfg.activeProfile]);
                for (int i = g_cfg.activeProfile; i < oldCount - 1; ++i)
                    g_cfg.profileEnabled[i] = g_cfg.profileEnabled[i + 1];
                g_cfg.profileEnabled[oldCount - 1] = NULL;
            } else {
                free(g_cfg.profileEnabled[oldCount - 1]);
                g_cfg.profileEnabled[oldCount - 1] = NULL;
                g_cfg.activeProfile = oldCount - 2;
            }
            g_cfg.profileCount = oldCount - 1;
            if (g_cfg.activeProfile < 0) g_cfg.activeProfile = 0;
            if (g_cfg.activeProfile >= g_cfg.profileCount)
                g_cfg.activeProfile = g_cfg.profileCount - 1;
            config_apply_current();
            apply_game_config();
            config_save();
            InvalidateRect(g_hwnd, NULL, FALSE);
        }
        break;
    case HIT_REFRESH:
        scan_mods();
        update_scroll_metrics();
        InvalidateRect(g_hwnd, NULL, FALSE);
        break;
    case HIT_DISABLE_ALL:
        for (int i = 0; i < g_modCount; ++i) g_mods[i].enabled = 0;
        config_update_current();
        apply_game_config();
        InvalidateRect(g_hwnd, NULL, FALSE);
        break;
    case HIT_START:
        launch_game();
        break;
    case HIT_LANG_ZH:
        set_game_language(L"l_simp_chinese");
        break;
    case HIT_LANG_EN:
        set_game_language(L"l_english");
        break;
    case HIT_SCALE_100:
        set_gui_scale(1.0);
        break;
    case HIT_SCALE_125:
        set_gui_scale(1.25);
        break;
    case HIT_SCALE_150:
        set_gui_scale(1.5);
        break;
    case HIT_LOWMEM:
        set_low_memory(!g_cfg.lowMemory);
        break;
    default:
        break;
    }
}

static void ensure_back_buffer(HDC hdc, int w, int h)
{
    if (g_backDC && g_backBmp && g_backW == w && g_backH == h) return;
    if (g_backDC) {
        if (g_backOldBmp) SelectObject(g_backDC, g_backOldBmp);
        DeleteDC(g_backDC);
        g_backDC = NULL;
        g_backOldBmp = NULL;
    }
    if (g_backBmp) {
        DeleteObject(g_backBmp);
        g_backBmp = NULL;
    }
    g_backDC = CreateCompatibleDC(hdc);
    g_backBmp = CreateCompatibleBitmap(hdc, w, h);
    g_backOldBmp = SelectObject(g_backDC, g_backBmp);
    g_backW = w;
    g_backH = h;
}

static LRESULT CALLBACK WndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam)
{
    switch (msg) {
    case WM_CREATE:
        g_hwnd = hwnd;
        compute_layout();
        ensure_fonts();
        return 0;

    case WM_SIZE:
        compute_layout();
        ensure_fonts();
        InvalidateRect(hwnd, NULL, FALSE);
        return 0;

    case WM_ERASEBKGND:
        return 1;

    case WM_PAINT: {
        PAINTSTRUCT ps;
        HDC hdc = BeginPaint(hwnd, &ps);
        RECT cr;
        GetClientRect(hwnd, &cr);
        int w = cr.right - cr.left;
        int h = cr.bottom - cr.top;
        if (w > 0 && h > 0) {
            if (w != g_winW || h != g_winH) {
                compute_layout();
                ensure_fonts();
            }
            ensure_back_buffer(hdc, w, h);
            paint_all(g_backDC);
            BitBlt(hdc, 0, 0, w, h, g_backDC, 0, 0, SRCCOPY);
        }
        EndPaint(hwnd, &ps);
        return 0;
    }

    case WM_LBUTTONDOWN: {
        SetFocus(hwnd);
        POINT pt = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
        int id = hit_button(pt);
        if (id != HIT_NONE) {
            if (button_enabled(id)) {
                g_pressedId = id;
                SetCapture(hwnd);
                InvalidateRect(hwnd, NULL, FALSE);
            }
            return 0;
        }
        if (g_view == VIEW_MODS && PtInRect(&L.list, pt)) {
            update_scroll_metrics();
            if (scrollbar_hit_area(pt)) {
                begin_scroll_drag(pt);
                return 0;
            }
            g_listDown = TRUE;
            g_dragMoved = FALSE;
            g_downRow = mod_index_at(pt);
            g_downX = pt.x;
            g_downY = pt.y;
            g_downScroll = g_scroll;
            SetCapture(hwnd);
            InvalidateRect(hwnd, NULL, FALSE);
            return 0;
        }
        return 0;
    }

    case WM_MOUSEMOVE: {
        POINT pt = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
        if (g_scrollDrag) {
            drag_scroll_to(pt.y);
            return 0;
        }
        if (g_listDown) {
            if (abs(pt.y - g_downY) > SS(8)) g_dragMoved = TRUE;
            if (g_dragMoved) {
                int newScroll = g_downScroll - (pt.y - g_downY);
                if (newScroll < 0) newScroll = 0;
                if (newScroll > g_maxScroll) newScroll = g_maxScroll;
                if (newScroll != g_scroll) {
                    g_scroll = newScroll;
                    update_scroll_metrics();
                    InvalidateRect(hwnd, NULL, FALSE);
                }
            }
        }
        return 0;
    }

    case WM_LBUTTONUP: {
        POINT pt = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
        if (g_scrollDrag) {
            g_scrollDrag = FALSE;
            g_thumbDragOffset = 0;
            ReleaseCapture();
            InvalidateRect(hwnd, NULL, FALSE);
            return 0;
        }
        if (g_listDown) {
            int downRow = g_downRow;
            BOOL moved = g_dragMoved;
            g_listDown = FALSE;
            g_dragMoved = FALSE;
            g_downRow = -1;
            if (!moved) {
                int idx = mod_index_at(pt);
                if (idx >= 0 && idx == downRow) toggle_mod(idx);
            }
            ReleaseCapture();
            InvalidateRect(hwnd, NULL, FALSE);
            return 0;
        }
        if (g_pressedId != 0) {
            int id = g_pressedId;
            int hit = hit_button(pt);
            g_pressedId = 0;
            if (hit == id && button_enabled(id)) on_button(id);
            ReleaseCapture();
            InvalidateRect(hwnd, NULL, FALSE);
            return 0;
        }
        return 0;
    }

    case WM_CAPTURECHANGED:
        g_pressedId = 0;
        g_listDown = FALSE;
        g_dragMoved = FALSE;
        g_downRow = -1;
        g_scrollDrag = FALSE;
        g_thumbDragOffset = 0;
        InvalidateRect(hwnd, NULL, FALSE);
        return 0;

    case WM_MOUSEWHEEL:
        if (g_view == VIEW_MODS) {
            int delta = GET_WHEEL_DELTA_WPARAM(wParam);
            int step = (SS(64) + SS(8)) * 3;
            g_scroll -= (delta / WHEEL_DELTA) * step;
            update_scroll_metrics();
            InvalidateRect(hwnd, NULL, FALSE);
        }
        return 0;

    case WM_KEYDOWN:
        if (wParam == VK_ESCAPE && g_view == VIEW_SETTINGS) {
            g_view = VIEW_MODS;
            InvalidateRect(hwnd, NULL, FALSE);
            return 0;
        }
        if (wParam == VK_F5) {
            scan_mods();
            update_scroll_metrics();
            InvalidateRect(hwnd, NULL, FALSE);
            return 0;
        }
        break;

    case WM_CLOSE:
        config_build_current_enabled();
        config_save();
        DestroyWindow(hwnd);
        return 0;

    case WM_DESTROY:
        PostQuitMessage(0);
        return 0;

    default:
        break;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE hPrev, LPWSTR cmdLine, int show)
{
    (void)hPrev;
    (void)cmdLine;
    (void)show;
    SetProcessDPIAware();
    init_paths();
    load_font();
    config_load();
    scan_mods();
    dlc_scan();
    if (!g_configExists) {
        config_import_enabled_from_dlc();
        config_save();
    }

    WNDCLASSEXW wc;
    memset(&wc, 0, sizeof(wc));
    wc.cbSize = sizeof(wc);
    wc.style = CS_HREDRAW | CS_VREDRAW;
    wc.lpfnWndProc = WndProc;
    wc.hInstance = hInstance;
    wc.hCursor = LoadCursorW(NULL, IDC_ARROW);
    wc.hIcon = LoadIconW(NULL, IDI_APPLICATION);
    wc.hIconSm = wc.hIcon;
    wc.hbrBackground = NULL;
    wc.lpszClassName = L"HOI4LauncherWnd";
    if (!RegisterClassExW(&wc)) {
        MessageBoxW(NULL, L"无法注册窗口类。", L"HOI4 启动器", MB_ICONERROR | MB_OK);
        return 1;
    }

    RECT wa;
    if (!SystemParametersInfoW(SPI_GETWORKAREA, 0, &wa, 0) ||
        wa.right <= wa.left || wa.bottom <= wa.top) {
        wa.left = 0;
        wa.top = 0;
        wa.right = GetSystemMetrics(SM_CXSCREEN);
        wa.bottom = GetSystemMetrics(SM_CYSCREEN);
    }
    g_hwnd = CreateWindowExW(WS_EX_APPWINDOW, wc.lpszClassName, L"钢铁雄心 IV",
                             WS_POPUP | WS_VISIBLE,
                             wa.left, wa.top, wa.right - wa.left, wa.bottom - wa.top,
                             NULL, NULL, hInstance, NULL);
    if (!g_hwnd) {
        MessageBoxW(NULL, L"无法创建启动器窗口。", L"HOI4 启动器", MB_ICONERROR | MB_OK);
        return 1;
    }
    ShowWindow(g_hwnd, SW_SHOW);
    UpdateWindow(g_hwnd);
    SetForegroundWindow(g_hwnd);

    MSG m;
    while (GetMessageW(&m, NULL, 0, 0) > 0) {
        TranslateMessage(&m);
        DispatchMessageW(&m);
    }
    destroy_fonts();
    return (int)m.wParam;
}
