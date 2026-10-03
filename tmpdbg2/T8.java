import java.util.regex.*;
public class T8 {
  static void t(String pat, String in, boolean expect) {
    boolean r = Pattern.compile(pat).matcher(in).matches();
    System.out.println((r==expect?"OK ":"BAD") + " matches(\"" + pat + "\", \"" + in + "\") = " + r + " (期望 " + expect + ")");
  }
  public static void main(String[] a){
    t("^ab_", "ab_", true);      // _ 在 pattern
    t("^ab_c$", "ab_c", true);   // _ 在 pattern
    t("^a_c$", "axc", false);    // _ 不作通配(正则里_是字面量), 期望 false
    t("^abc$", "ab_c", false);   // _ 在 input, pattern 无
    t("^ab_c$", "abxc", false);  // 对照
  }
}
