package hooktest.win32ex;

import java.util.Arrays;
import java.util.List;

import com.sun.jna.Pointer;
import com.sun.jna.Structure;

// A file operation of the shell (SHFileOperationW): FO_DELETE with FOF_ALLOWUNDO moves to the Recycle
// Bin. The paths are wide (WCHAR) strings in memory: pFrom ends each path with a null, and the list
// with another. As the 64-bit shellapi.h lays it out (the default alignment; W10Wheel runs on a
// 64-bit JVM only).
public class SHFILEOPSTRUCT extends Structure {
    public Pointer hwnd;
    public int wFunc;
    public Pointer pFrom;
    public Pointer pTo;
    public short fFlags;
    public int fAnyOperationsAborted;
    public Pointer hNameMappings;
    public Pointer lpszProgressTitle;

    // Where a field is laid out (for the tests)
    public int offsetOf(String field) {
        return fieldOffset(field);
    }

    @Override
    protected List<String> getFieldOrder() {
        return Arrays.asList(new String[] { "hwnd", "wFunc", "pFrom", "pTo", "fFlags", "fAnyOperationsAborted",
                                            "hNameMappings", "lpszProgressTitle" });
    }
}
