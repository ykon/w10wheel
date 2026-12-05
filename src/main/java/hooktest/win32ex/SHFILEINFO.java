package hooktest.win32ex;

import com.sun.jna.Pointer;
import com.sun.jna.Structure;

// The information of a file or of a shell item (SHGetFileInfoW): the chars are wide (WCHAR)
@Structure.FieldOrder({ "hIcon", "iIcon", "dwAttributes", "szDisplayName", "szTypeName" })
public class SHFILEINFO extends Structure {
    public Pointer hIcon;
    public int iIcon;
    public int dwAttributes;
    public char[] szDisplayName = new char[260];
    public char[] szTypeName = new char[80];
}
