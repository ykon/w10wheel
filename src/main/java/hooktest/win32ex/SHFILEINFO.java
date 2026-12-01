package hooktest.win32ex;

import java.util.Arrays;
import java.util.List;

import com.sun.jna.Pointer;
import com.sun.jna.Structure;

// The information of a file or of a shell item (SHGetFileInfoW): the chars are wide (WCHAR)
public class SHFILEINFO extends Structure {
    public Pointer hIcon;
    public int iIcon;
    public int dwAttributes;
    public char[] szDisplayName = new char[260];
    public char[] szTypeName = new char[80];

    @Override
    protected List<String> getFieldOrder() {
        return Arrays.asList(new String[] { "hIcon", "iIcon", "dwAttributes", "szDisplayName", "szTypeName" });
    }
}
