package hooktest.win32ex;

import com.sun.jna.Structure;
import com.sun.jna.platform.win32.WinDef.*;

// https://msdn.microsoft.com/library/windows/desktop/ms645565.aspx
@Structure.FieldOrder({ "usUsagePage", "usUsage", "dwFlags", "hwndTarget" })
public class RAWINPUTDEVICE extends Structure {
    public short usUsagePage;
    public short usUsage;
    public int dwFlags;
    public HWND hwndTarget;
}
