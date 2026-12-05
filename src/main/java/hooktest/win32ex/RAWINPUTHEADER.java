package hooktest.win32ex;

import com.sun.jna.Structure;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.platform.win32.WinDef.WPARAM;

@Structure.FieldOrder({ "dwType", "dwSize", "hDevice", "wParam" })
public class RAWINPUTHEADER extends Structure {
    public int dwType;
    public int dwSize;
    public HANDLE hDevice;
    public WPARAM wParam;
}
