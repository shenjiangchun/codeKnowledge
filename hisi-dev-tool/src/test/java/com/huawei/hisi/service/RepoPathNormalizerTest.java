package com.huawei.hisi.service;

import com.huawei.hisi.service.RepoPathNormalizer.InvalidRepoPathException;
import com.huawei.hisi.service.RepoPathNormalizer.Reject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v6.0 2.1 路径翻译层：仓库相对路径归一化（design §4.2）。 */
class RepoPathNormalizerTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // 斜杠混用 / 重复斜杠 / 当前目录 / 末尾斜杠
            "src\\main\\java\\com\\x\\Foo.java|src/main/java/com/x/Foo.java",
            "src//main///java/com/x/Foo.java|src/main/java/com/x/Foo.java",
            "./src/main/java/com/x/Foo.java|src/main/java/com/x/Foo.java",
            "src/main/java/com/x/Foo.java/|src/main/java/com/x/Foo.java",
            // 中文与空格：原样保留，不解码、不去空格
            "src/main/java/服务/订单 服务.java|src/main/java/服务/订单 服务.java",
            "doc/a%20b.md|doc/a%20b.md",
            "doc/a+b.md|doc/a+b.md",
            // design「剥 ..」：纵深防御，越过仓库根的 .. 直接丢弃
            "a/../b.java|b.java",
            "src/main/../test/Foo.java|src/test/Foo.java",
            "../../etc/passwd|etc/passwd",
            "a\\..\\..\\b.java|b.java",
    })
    void normalizesVariantsToOneSpelling(String raw, String expected) {
        assertEquals(expected, RepoPathNormalizer.normalize(raw));
    }

    @Test
    void blankIsRejected() {
        for (String raw : new String[]{null, "", "   "}) {
            assertEquals(Reject.BLANK, assertThrows(InvalidRepoPathException.class,
                    () -> RepoPathNormalizer.normalize(raw)).reason());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/etc/passwd", "//server/share/x", "\\\\server\\share\\x", "C:/Windows/win.ini",
            "c:\\Windows\\win.ini", "C:win.ini", "\\\\?\\C:\\x"})
    void absolutePathsAreRejected(String raw) {
        assertTrue(RepoPathNormalizer.isAbsolute(raw));
        InvalidRepoPathException e = assertThrows(InvalidRepoPathException.class, () -> RepoPathNormalizer.normalize(raw));
        assertEquals(Reject.ABSOLUTE, e.reason());
        assertEquals(400, e.code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", "a/../b", "a\\..\\b", "..\\x", "a/..", "../x", "a/b/../../c"})
    void parentSegmentsAreDetected(String raw) {
        assertTrue(RepoPathNormalizer.hasParentSegment(raw));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a..b", "...", "a..", "..a", ".a", "x/..a/b", "a.b/c"})
    void similarLookingNamesAreNotParentSegments(String raw) {
        assertFalse(RepoPathNormalizer.hasParentSegment(raw));
    }

    @Test
    void controlCharsAndOverlongPathsAreRejected() {
        assertEquals(Reject.CONTROL_CHAR, assertThrows(InvalidRepoPathException.class,
                () -> RepoPathNormalizer.normalize("src/a\u0000b.java")).reason());
        assertEquals(Reject.CONTROL_CHAR, assertThrows(InvalidRepoPathException.class,
                () -> RepoPathNormalizer.normalize("src/a\nb.java")).reason());
        assertEquals(Reject.TOO_LONG, assertThrows(InvalidRepoPathException.class,
                () -> RepoPathNormalizer.normalize("a".repeat(RepoPathNormalizer.MAX_LENGTH + 1))).reason());
    }

    @Test
    void pathThatNormalizesToNothingIsRejected() {
        assertEquals(Reject.EMPTY, assertThrows(InvalidRepoPathException.class,
                () -> RepoPathNormalizer.normalize(".")).reason());
        assertEquals(Reject.EMPTY, assertThrows(InvalidRepoPathException.class,
                () -> RepoPathNormalizer.normalize("./")).reason());
    }

    @Test
    void rejectMessageNeverEchoesMoreThan200Chars() {
        InvalidRepoPathException e = RepoPathNormalizer.reject(Reject.PARENT_SEGMENT, "..".repeat(300));
        assertTrue(e.getMessage().length() < 240, "拒绝信息里的原路径应截断");
    }
}
