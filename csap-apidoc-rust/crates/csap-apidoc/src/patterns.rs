//! 内置正则(对应 Java `ValidatePatternType`,与 Go 版同一份,含对 Java 原版写错项的修正),
//! 以及把 Java / Go 写法的正则编译成 Rust regex 的转换。

use regex::Regex;

pub struct Pattern {
    pub code: &'static str,
    pub descr: &'static str,
    pub pattern: &'static str,
}

pub const PATTERNS: &[Pattern] = &[
    Pattern {
        code: "PATTERN_00",
        descr: r#"不能为空"#,
        pattern: r#"NotNull"#,
    },
    Pattern {
        code: "PATTERN_01",
        descr: r#"不能为空字符串"#,
        pattern: r#"NotEmpty"#,
    },
    Pattern {
        code: "PATTERN_1",
        descr: r#"数字"#,
        pattern: r#"^[0-9]*$"#,
    },
    Pattern {
        code: "PATTERN_2",
        descr: r#"n位的数字"#,
        pattern: r#"^\d{13}$"#,
    },
    Pattern {
        code: "PATTERN_3",
        descr: r#"至少n位的数字"#,
        pattern: r#"^\d{13,}$"#,
    },
    Pattern {
        code: "PATTERN_4",
        descr: r#"m-n位的数字"#,
        pattern: r#"^\d{10,20}$"#,
    },
    Pattern {
        code: "PATTERN_5",
        descr: r#"零和非零开头的数字"#,
        pattern: r#"^(0|[1-9][0-9]*)$"#,
    },
    Pattern {
        code: "PATTERN_6",
        descr: r#"非零开头的最多带两位小数的数字"#,
        pattern: r#"^([1-9][0-9]*)+(\.[0-9]{1,2})?$"#,
    },
    Pattern {
        code: "PATTERN_7",
        descr: r#"带1-2位小数的正数或负数"#,
        pattern: r#"^(\-)?\d+(\.\d{1,2})$"#,
    },
    Pattern {
        code: "PATTERN_8",
        descr: r#"正数、负数、和小数"#,
        pattern: r#"^(\-|\+)?\d+(\.\d+)?$"#,
    },
    Pattern {
        code: "PATTERN_9",
        descr: r#"有两位小数的正实数"#,
        pattern: r#"^[0-9]+(\.[0-9]{2})?$"#,
    },
    Pattern {
        code: "PATTERN_10",
        descr: r#"有1~3位小数的正实数"#,
        pattern: r#"^[0-9]+(\.[0-9]{1,3})?$"#,
    },
    Pattern {
        code: "PATTERN_11",
        descr: r#"非零的正整数"#,
        pattern: r#"^[1-9]\d*$"#,
    },
    Pattern {
        code: "PATTERN_12",
        descr: r#"非零的负整数"#,
        pattern: r#"^\-[1-9][0-9]*$"#,
    },
    Pattern {
        code: "PATTERN_13",
        descr: r#"非负整数"#,
        pattern: r#"^\d+$"#,
    },
    Pattern {
        code: "PATTERN_14",
        descr: r#"非正整数"#,
        pattern: r#"^(-[1-9]\d*|0)$"#,
    },
    Pattern {
        code: "PATTERN_15",
        descr: r#"非负浮点数"#,
        pattern: r#"^\d+(\.\d+)?$"#,
    },
    Pattern {
        code: "PATTERN_16",
        descr: r#"非正浮点数"#,
        pattern: r#"^((-\d+(\.\d+)?)|(0+(\.0+)?))$"#,
    },
    Pattern {
        code: "PATTERN_17",
        descr: r#"正浮点数"#,
        pattern: r#"^([1-9]\d*\.\d*|0\.\d*[1-9]\d*)$"#,
    },
    Pattern {
        code: "PATTERN_18",
        descr: r#"负浮点数"#,
        pattern: r#"^-([1-9]\d*\.\d*|0\.\d*[1-9]\d*)$"#,
    },
    Pattern {
        code: "PATTERN_19",
        descr: r#"浮点数"#,
        pattern: r#"^(-?\d+)(\.\d+)?$"#,
    },
    Pattern {
        code: "PATTERN_20",
        descr: r#"汉字"#,
        pattern: r#"^[\x{4e00}-\x{9fa5}]{0,}$"#,
    },
    Pattern {
        code: "PATTERN_21",
        descr: r#"英文和数字"#,
        pattern: r#"^[A-Za-z0-9]+$"#,
    },
    Pattern {
        code: "PATTERN_22",
        descr: r#"长度为3-20的所有字符"#,
        pattern: r#"^.{3,20}$"#,
    },
    Pattern {
        code: "PATTERN_23",
        descr: r#"由26个英文字母组成的字符串"#,
        pattern: r#"^[A-Za-z]+$"#,
    },
    Pattern {
        code: "PATTERN_24",
        descr: r#"由26个大写英文字母组成的字符串"#,
        pattern: r#"^[A-Z]+$"#,
    },
    Pattern {
        code: "PATTERN_25",
        descr: r#"由26个小写英文字母组成的字符串"#,
        pattern: r#"^[a-z]+$"#,
    },
    Pattern {
        code: "PATTERN_26",
        descr: r#"由数字和26个英文字母组成的字符串"#,
        pattern: r#"^[A-Za-z0-9]+$"#,
    },
    Pattern {
        code: "PATTERN_27",
        descr: r#"由数字、26个英文字母或者下划线组成的字符串"#,
        pattern: r#"^\w+$"#,
    },
    Pattern {
        code: "PATTERN_28",
        descr: r#"中文、英文、数字包括下划线"#,
        pattern: r#"^[\x{4E00}-\x{9FA5}A-Za-z0-9_]+$"#,
    },
    Pattern {
        code: "PATTERN_29",
        descr: r#"由中文、英文、数字但不包括下划线等符号"#,
        pattern: r#"^[\x{4E00}-\x{9FA5}A-Za-z0-9]+$"#,
    },
    Pattern {
        code: "PATTERN_30",
        descr: r#"不能含有^%&',;=?$"等字符"#,
        pattern: r#"^[^%&',;=?$\x22]+$"#,
    },
    Pattern {
        code: "PATTERN_31",
        descr: r#"禁止输入含有~的字符"#,
        pattern: r#"^[^~\x22]+$"#,
    },
    Pattern {
        code: "PATTERN_32",
        descr: r#"Email地址"#,
        pattern: r#"^\w+([-+.]\w+)*@\w+([-.]\w+)*\.\w+([-.]\w+)*$"#,
    },
    Pattern {
        code: "PATTERN_33",
        descr: r#"域名"#,
        pattern: r#"^[a-zA-Z0-9][-a-zA-Z0-9]{0,62}(\.[a-zA-Z0-9][-a-zA-Z0-9]{0,62})+\.?$"#,
    },
    Pattern {
        code: "PATTERN_34",
        descr: r#"InternetURL"#,
        pattern: r#"^https?://([\w-]+\.)+[\w-]+(/[\w\-./?%&=]*)?$"#,
    },
    Pattern {
        code: "PATTERN_35",
        descr: r#"手机号码"#,
        pattern: r#"^1[3-9]\d{9}$"#,
    },
    Pattern {
        code: "PATTERN_36",
        descr: r#"电话号码"#,
        pattern: r#"^(\(\d{3,4}\)|\d{3,4}-)?\d{7,8}$"#,
    },
    Pattern {
        code: "PATTERN_37",
        descr: r#"国内电话号码"#,
        pattern: r#"^(\d{3}-\d{8}|\d{4}-\d{7})$"#,
    },
    Pattern {
        code: "PATTERN_38",
        descr: r#"身份证号(15位、18位数字),最后一位是校验位,可能为数字或字符X"#,
        pattern: r#"^(\d{15}|\d{17}[\dXx])$"#,
    },
    Pattern {
        code: "PATTERN_39",
        descr: r#"日期格式"#,
        pattern: r#"^\d{4}-\d{1,2}-\d{1,2}$"#,
    },
    Pattern {
        code: "PATTERN_40",
        descr: r#"一年的12个月(01～09和1～12)"#,
        pattern: r#"^(0?[1-9]|1[0-2])$"#,
    },
    Pattern {
        code: "PATTERN_41",
        descr: r#"一个月的31天(01～09和1～31)"#,
        pattern: r#"^((0?[1-9])|((1|2)[0-9])|30|31)$"#,
    },
    Pattern {
        code: "PATTERN_42",
        descr: r#"xml文件"#,
        pattern: r#"^([a-zA-Z]+-?)+[a-zA-Z0-9]+\.[xX][mM][lL]$"#,
    },
    Pattern {
        code: "PATTERN_43",
        descr: r#"中国邮政编码"#,
        pattern: r#"^[1-9]\d{5}$"#,
    },
    Pattern {
        code: "PATTERN_44",
        descr: r#"IPv4地址"#,
        pattern: r#"^((2(5[0-5]|[0-4]\d))|[0-1]?\d{1,2})(\.((2(5[0-5]|[0-4]\d))|[0-1]?\d{1,2})){3}$"#,
    },
];

/// Java、Go 的 `\d` `\w` `\s` 只匹配 ASCII,Rust 默认按 Unicode 匹配,这里改写成 ASCII 写法;
/// 字符类里的 `[`、`&`、`~` 在 Java/Go 里基本是普通字符,Rust 里有特殊含义,一并转义。
fn translate(pattern: &str) -> String {
    let chars: Vec<char> = pattern.chars().collect();
    let mut out = String::with_capacity(pattern.len());
    let mut in_class = false;
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if c == '\\' && i + 1 < chars.len() {
            let e = chars[i + 1];
            i += 2;
            let class = match e {
                'd' => Some("[:digit:]"),
                'D' => Some("[:^digit:]"),
                'w' => Some("[:word:]"),
                'W' => Some("[:^word:]"),
                's' => Some(r"\t\n\x0C\r "),
                _ => None,
            };
            match (class, e) {
                (Some(set), 's') if in_class => out.push_str(set),
                (Some(set), 's') => out.push_str(&format!("[{set}]")),
                (Some(set), _) if in_class => out.push_str(set),
                (Some(set), _) => out.push_str(&format!("[{set}]")),
                (None, 'S') => out.push_str(r"[^\t\n\x0C\r ]"),
                (None, 'b' | 'B') if !in_class => out.push_str(&format!(r"(?-u:\{e})")),
                (None, _) => {
                    out.push('\\');
                    out.push(e);
                }
            }
            // `[\w-.]` 里类后面的 `-` 是普通字符
            if in_class
                && matches!(e, 'd' | 'D' | 'w' | 'W' | 's' | 'S')
                && chars.get(i) == Some(&'-')
                && chars.get(i + 1) != Some(&']')
            {
                out.push_str(r"\-");
                i += 1;
            }
            continue;
        }
        i += 1;
        match c {
            '[' if !in_class => {
                in_class = true;
                out.push('[');
                if chars.get(i) == Some(&'^') {
                    out.push('^');
                    i += 1;
                }
                if chars.get(i) == Some(&']') {
                    out.push_str(r"\]");
                    i += 1;
                }
            }
            '[' if chars.get(i) == Some(&':') => out.push('['), // [:alpha:] 这类
            '[' | '&' | '~' if in_class => {
                out.push('\\');
                out.push(c);
            }
            ']' if in_class => {
                // [:alpha:] 的右括号不结束字符类
                if !out.ends_with(':') || !out.contains("[:") {
                    in_class = false;
                }
                out.push(']');
            }
            _ => out.push(c),
        }
    }
    out
}

/// 编译正则。`pattern` 可以是内置规则名(如 `PATTERN_35`)。
/// 与 Java `Matcher.matches()` 一致,要求整串匹配。
pub(crate) fn compile(pattern: &str) -> Result<Regex, regex::Error> {
    let pattern = PATTERNS
        .iter()
        .find(|p| p.code == pattern.trim())
        .map_or(pattern, |p| p.pattern);
    Regex::new(&format!("^(?:{})$", translate(pattern)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ok(pattern: &str, value: &str) -> bool {
        compile(pattern).unwrap().is_match(value)
    }

    #[test]
    fn builtins_compile() {
        for p in PATTERNS {
            if !p.pattern.starts_with("Not") {
                compile(p.code).unwrap_or_else(|e| panic!("{}: {e}", p.code));
            }
        }
    }

    #[test]
    fn full_match() {
        assert!(ok("[0-9]+", "123"));
        for bad in ["a123", "123a", "", "1\n"] {
            assert!(!ok("[0-9]+", bad), "{bad:?}");
        }
        assert!(ok("a|b", "a"));
        assert!(!ok("a|b", "ab"));
    }

    #[test]
    fn java_semantics() {
        assert!(!ok(r"\d+", "١٢٣")); // 只认 ASCII 数字
        assert!(!ok(r"\w+", "中文"));
        assert!(ok(r"[\w-.]+", "a-b.c_1"));
        assert!(ok(r"[\d\s]+", "1 2"));
        assert!(ok(r"[[&~]+", "[&~"));
        assert!(ok(r"[[:alpha:]]+x", "abx"));
        assert!(ok(r"^[\u4e00-\u9fa5]+$", "中文"));
        assert!(ok("PATTERN_20", "中文"));
        assert!(ok("PATTERN_34", "https://a-b.example.com/x-y?q=1"));
        assert!(ok("PATTERN_35", "13800000000"));
        assert!(!ok("PATTERN_35", "12800000000"));
    }
}
