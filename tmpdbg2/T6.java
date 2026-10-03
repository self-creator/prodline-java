import java.util.regex.*;
public class T6 {
  static String t(String pat, String input, boolean useFind) {
    try {
      Matcher m = Pattern.compile(pat).matcher(input);
      boolean r = useFind ? m.find() : m.matches();
      String g = "";
      try { g = p1(m); } catch (Throwable tt) { g = "g1ERR:" + tt.getClass().getSimpleName(); }
      return pat + " | " + input + " | " + (useFind?"find":"matches") + " => " + r + " " + g;
    } catch (Throwable t) { return pat + " | " + input + " | EX " + t; }
  }
  static String p1(Matcher m){ return m.groupCount()>=0 ? "g1="+safe(m) : ""; }
  static String safe(Matcher m){ try { return m.group(1); } catch(Throwable t){ return "ERR"; } }
  public static void main(String[] a){
    System.out.println(t("^(\\d+)_", "12_ab", false));
    System.out.println(t("^(\\d+)_", "12_ab", true));
    System.out.println(t("^ab(c)", "abc", false));
    System.out.println(t("^(c)$", "c", false));
    System.out.println(t("^(x)", "x", false));
    System.out.println(t("^[0-9]+_", "12_ab", false));
    System.out.println(t("^[0-9](0-9)?", "12_ab", true));
    System.out.println(t("^(abc)", "abc", true));
    System.out.println(t("abc(def)", "xxabcdef", true));
  }
}
