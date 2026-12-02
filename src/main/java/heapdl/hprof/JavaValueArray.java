package heapdl.hprof;

public class JavaValueArray extends JavaThing {

    private final Byte[] elements;
    private char[] chars;
    private int length = 0;

    public JavaValueArray(long id, long classId, String className, Byte[] elements, StackTrace stackTrace) {
        super(id, classId, className, stackTrace);
        this.elements = elements;
        if (elements != null) {
            this.length = elements.length;
        }
    }

    /** Elements of a char[] kept for string decoding (JDK 8 strings), or null. */
    public char[] getChars() {
        return chars;
    }

    public JavaValueArray withChars(char[] chars) {
        this.chars = chars;
        this.length = chars.length;
        return this;
    }

    public Byte[] getElements() {
        return elements;
    }

    public int getLength() {
        return length;
    }
}
