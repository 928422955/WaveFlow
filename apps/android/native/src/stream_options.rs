use super::{MediaError, StreamOutput, StreamQuality, fnos};

pub(super) fn stream_quality(
    quality: StreamQuality,
) -> Result<fnos::playback::Quality, MediaError> {
    let bitrate = u64::try_from(quality.bitrate).map_err(|_| MediaError::QualityUnavailable)?;
    fnos::playback::Quality::new(quality.resolution, bitrate)
        .map_err(|_| MediaError::QualityUnavailable)
}

pub(super) fn non_negative(value: i64) -> Result<u64, MediaError> {
    u64::try_from(value).map_err(|_| MediaError::Invalid)
}

pub(super) fn stream_output(output: StreamOutput) -> Result<fnos::playback::Output, MediaError> {
    if !output.duration.is_finite() || output.duration < 0.0 {
        return Err(MediaError::Invalid);
    }
    let audio_index = output
        .audio_index
        .map(|value| u32::try_from(value).map_err(|_| MediaError::Invalid))
        .transpose()?;
    let audio_ordinal = u32::try_from(output.audio_ordinal).map_err(|_| MediaError::Invalid)?;
    let subtitle_index = output
        .subtitle_index
        .map(|value| u32::try_from(value).map_err(|_| MediaError::Invalid))
        .transpose()?;
    let subtitle_ordinal =
        u32::try_from(output.subtitle_ordinal).map_err(|_| MediaError::Invalid)?;
    Ok(fnos::playback::Output::from_tracks(
        output.duration,
        audio_index,
        audio_ordinal,
        subtitle_index,
        subtitle_ordinal,
        output.subtitle_enabled,
        output.stereo,
        output.sdr,
    ))
}
