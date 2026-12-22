//! Reads password CSV exports from Chrome, Edge, Firefox, Safari, Bitwarden, and similar tools.

use serde_json::{json, Value};

#[derive(Debug, Default)]
pub struct CsvImport {
    pub items: Vec<Value>,
    /// Line numbers that could not be imported, with the reason. Never contains secrets.
    pub skipped: Vec<(usize, &'static str)>,
}

/// Splits CSV text into `(line number, fields)` following RFC 4180: quoted fields may contain
/// commas, doubled quotes, and line breaks. Values are not trimmed.
fn parse_rows(text: &str) -> Result<Vec<(usize, Vec<String>)>, String> {
    let mut rows = Vec::new();
    let mut row: Vec<String> = Vec::new();
    let mut field = String::new();
    let mut quoted = false;
    let mut line = 1;
    let mut row_line = 1;
    let mut chars = text.strip_prefix('\u{feff}').unwrap_or(text).chars().peekable();

    while let Some(c) = chars.next() {
        if c == '\n' {
            line += 1;
        }
        if quoted {
            match c {
                '"' if chars.peek() == Some(&'"') => {
                    chars.next();
                    field.push('"');
                }
                '"' => quoted = false,
                _ => field.push(c),
            }
            continue;
        }
        match c {
            '"' if field.is_empty() => quoted = true,
            ',' => row.push(std::mem::take(&mut field)),
            '\r' if chars.peek() == Some(&'\n') => {}
            '\n' => {
                row.push(std::mem::take(&mut field));
                rows.push((row_line, std::mem::take(&mut row)));
                row_line = line;
            }
            _ => field.push(c),
        }
    }
    if quoted {
        return Err(format!("Unclosed quote in the record that starts on line {}.", row_line));
    }
    if !field.is_empty() || !row.is_empty() {
        row.push(field);
        rows.push((row_line, row));
    }
    rows.retain(|(_, r)| r.iter().any(|f| !f.is_empty()));
    Ok(rows)
}

fn find_column(header: &[String], names: &[&str]) -> Option<usize> {
    names.iter().find_map(|name| {
        header
            .iter()
            .position(|h| h.trim().eq_ignore_ascii_case(name))
    })
}

/// Columns are located by header name. Guessing by position could file a password under a field
/// that is shown in the clear, so an unknown layout is an error.
pub fn parse_password_csv(text: &str, run_id: &str) -> Result<CsvImport, String> {
    let mut rows = parse_rows(text)?.into_iter();
    let (_, header) = rows.next().ok_or("The CSV file is empty.")?;
    let need = |label: &str, names: &[&str]| {
        find_column(&header, names).ok_or_else(|| {
            format!(
                "No {} column found. Expected a header row such as \"name,url,username,password\".",
                label
            )
        })
    };
    let user_col = need("username", &["username", "login_username", "user name", "email", "login"])?;
    let pass_col = need("password", &["password", "login_password"])?;
    let url_col = find_column(&header, &["url", "login_uri", "website", "web site", "hostname"]);
    let name_col = find_column(&header, &["name", "title"]);
    let note_col = find_column(&header, &["note", "notes"]);
    let totp_col = find_column(&header, &["login_totp", "otpauth", "totp"]);
    if url_col.is_none() && name_col.is_none() {
        return Err("No url or name column found in the CSV header.".into());
    }

    let mut out = CsvImport::default();
    for (line, row) in rows {
        if row.len() != header.len() {
            out.skipped.push((line, "column count differs from the header"));
            continue;
        }
        let get = |col: Option<usize>| col.map(|c| row[c].as_str()).unwrap_or("");
        let url = get(url_col).trim();
        let user = row[user_col].trim();
        let pass = &row[pass_col];
        let name = Some(get(name_col).trim())
            .filter(|s| !s.is_empty())
            .unwrap_or(url);
        let problem = if user.is_empty() {
            Some("no username")
        } else if pass.is_empty() {
            Some("no password")
        } else if name.is_empty() {
            Some("no url or name")
        } else {
            None
        };
        if let Some(reason) = problem {
            out.skipped.push((line, reason));
            continue;
        }
        let mut params = json!({
            // Unique per run: reimporting is harmless because identical content is "unchanged",
            // while a key based on content would ignore a password that was changed back.
            "idempotency_key": format!("csv-{}-{}", run_id, line),
            "service_name": name,
            "service_domain": url,
            "email_or_username": user,
            "password_secret": pass,
        });
        for (key, value) in [("notes", get(note_col)), ("totp_secret", get(totp_col))] {
            if !value.trim().is_empty() {
                params[key] = json!(value);
            }
        }
        out.items.push(json!({ "op": "upsert_credential", "params": params }));
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn chrome_export_keeps_commas_quotes_newlines_and_spaces() {
        let csv = "\u{feff}name,url,username,password,note\r\n\
                   Site,https://site.com/login,u@x.com,\"p,w\"\"1\",\r\n\
                   ,https://b.com,bob,\" lead\nline2 \",\"a, b\"\r\n\
                   Broken,https://c.com,carl\r\n\
                   NoUser,https://d.com,,pw,\r\n";
        let r = parse_password_csv(csv, "t").unwrap();
        assert_eq!(r.items[0]["params"]["password_secret"], "p,w\"1");
        assert_eq!(r.items[1]["params"]["password_secret"], " lead\nline2 ");
        assert_eq!(r.items[1]["params"]["service_name"], "https://b.com");
        assert_eq!(r.items[1]["params"]["notes"], "a, b");
        assert_eq!(r.items.len(), 2);
        assert_eq!(r.skipped.len(), 2);
        assert_eq!(r.skipped[0], (5, "column count differs from the header"));
    }

    #[test]
    fn firefox_and_bitwarden_columns_are_found_by_name() {
        let ff = "\"url\",\"username\",\"password\",\"httpRealm\",\"formActionOrigin\",\"guid\"\n\
                  \"https://a.com\",\"amy\",\"secret\",\"\",\"https://a.com\",\"{1}\"\n";
        let p = &parse_password_csv(ff, "t").unwrap().items[0]["params"];
        assert_eq!((p["email_or_username"].as_str(), p["password_secret"].as_str()), (Some("amy"), Some("secret")));

        let bw = "folder,name,notes,login_uri,login_username,login_password,login_totp\n,Mail,n,https://m.com,me,pw,SEED\n";
        let p = &parse_password_csv(bw, "t").unwrap().items[0]["params"];
        assert_eq!((p["service_name"].as_str(), p["password_secret"].as_str(), p["totp_secret"].as_str()), (Some("Mail"), Some("pw"), Some("SEED")));
    }

    #[test]
    fn unknown_layouts_are_refused() {
        for csv in ["", "a,b,c,d\n1,2,3,4\n", "https://x.com,u,p\n", "url,username,password\n\"open,u,p\n"] {
            assert!(parse_password_csv(csv, "t").is_err(), "{csv:?}");
        }
    }
}
