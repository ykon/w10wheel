package hooktest.win32ex;

import com.sun.jna.Pointer;
import com.sun.jna.Structure;

// final: the Pointer constructor calls read(), so no subclass may observe a partially built instance
@Structure.FieldOrder({ "header", "mouse" })
public final class RAWINPUT extends Structure {
    public RAWINPUTHEADER header;
    public RAWMOUSE mouse;

    public RAWINPUT() {
        super();
    }

    public RAWINPUT(Pointer ptr) {
        super(ptr);
        read();
    }
}
