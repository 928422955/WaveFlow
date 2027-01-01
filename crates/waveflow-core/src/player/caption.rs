use super::*;
use serde::Deserialize;

pub(super) const KEYS: [&str; 9] = [
    SUBTITLE_PROPERTIES[0],
    SUBTITLE_PROPERTIES[1],
    SUBTITLE_PROPERTIES[2],
    SUBTITLE_PROPERTIES[3],
    "sub-outline-color",
    "sub-back-color",
    "sub-shadow-offset",
    "sub-ass-override",
    "sub-border-style",
];

#[derive(Deserialize)]
pub struct Style {
    font: String,
    color: String,
    bold: bool,
    outline: f32,
    border: String,
    shadow: String,
    offset: u8,
    background: String,
    force: bool,
}

fn valid_color(value: &str, digits: usize) -> bool {
    value
        .strip_prefix('#')
        .is_some_and(|hex| hex.len() == digits && hex.bytes().all(|byte| byte.is_ascii_hexdigit()))
}

impl Player {
    pub(super) fn custom_caption(&mut self, style: Style) -> Result<()> {
        if style.font.len() > 128
            || style.font.chars().any(char::is_control)
            || ![&style.color, &style.border, &style.shadow]
                .into_iter()
                .all(|color| valid_color(color, 6))
            || !valid_color(&style.background, 8)
            || !(0.0..=6.0).contains(&style.outline)
            || style.offset > 8
        {
            return Err("invalid".into());
        }
        let current = KEYS.map(|key| self.read(key));
        if current.iter().any(String::is_empty) {
            return Err("playback".into());
        }
        let defaults = self
            .subtitle_defaults
            .get_or_insert_with(|| current.clone());
        let font = if style.font.trim().is_empty() {
            defaults[2].clone()
        } else {
            style.font
        };
        let (back, border_style) = if style.background.starts_with("#00") {
            (style.shadow, defaults[8].clone())
        } else {
            (style.background, "background-box".into())
        };
        let values = [
            style.color,
            style.outline.to_string(),
            font,
            if style.bold { "yes" } else { "no" }.into(),
            style.border,
            back,
            style.offset.to_string(),
            if style.force { "force" } else { "scale" }.into(),
            border_style,
        ];
        self.write_caption(current, values)
    }

    pub(super) fn write_caption(
        &self,
        current: [String; KEYS.len()],
        values: [String; KEYS.len()],
    ) -> Result<()> {
        for (index, key) in KEYS.iter().enumerate() {
            if current[index] != values[index]
                && let Err(error) = self.write(self.api.set, key, &values[index])
            {
                for (previous, value) in KEYS[..index].iter().zip(&current) {
                    let _ = self.write(self.api.set, previous, value);
                }
                return Err(error);
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_invalid_colors() {
        assert!(valid_color("#FF1144", 6));
        assert!(!valid_color("#FF1144xx", 8));
        assert!(!valid_color("#FF1144", 8));
    }
}
