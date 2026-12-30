use libloading::os::windows::{LOAD_LIBRARY_SEARCH_SYSTEM32, Library};
use std::ffi::{c_char, c_void};

type Open = unsafe extern "C" fn(*const c_char, *mut i32) -> *mut c_void;
type Close = unsafe extern "C" fn(*mut c_void);
type SortKey = unsafe extern "C" fn(*const c_void, *const u16, i32, *mut u8, i32) -> i32;

struct Collator {
    handle: *mut c_void,
    close: Close,
    sort_key: SortKey,
    _library: Library,
}

impl Drop for Collator {
    /// 先释放本轮排序器，再由字段析构卸载系统库。
    fn drop(&mut self) {
        unsafe { (self.close)(self.handle) }
    }
}

impl Collator {
    /// 仅从 System32 读取系统 ICU；缺失或不支持规则时让整批回到自然排序。
    fn open() -> Option<Self> {
        unsafe {
            let library = Library::load_with_flags("icu.dll", LOAD_LIBRARY_SEARCH_SYSTEM32).ok()?;
            let open = *library.get::<Open>(b"ucol_open").ok()?;
            let close = *library.get::<Close>(b"ucol_close").ok()?;
            let sort_key = *library.get::<SortKey>(b"ucol_getSortKey").ok()?;
            let mut status = 0;
            let handle = open(
                c"zh_CN@colNumeric=yes;colStrength=primary".as_ptr(),
                &mut status,
            );
            if handle.is_null() {
                return None;
            }
            let collator = Self {
                handle,
                close,
                sort_key,
                _library: library,
            };
            (status <= 0).then_some(collator)
        }
    }

    /// ICU 返回含结束符的实际字节数；长度不足时按要求扩大一次。
    fn key(&self, name: &str) -> Option<Vec<u8>> {
        let input = name.encode_utf16().collect::<Vec<_>>();
        let size = i32::try_from(input.len()).ok()?;
        let mut output = vec![0; name.len() + 16];
        for _ in 0..2 {
            let capacity = i32::try_from(output.len()).ok()?;
            let written = unsafe {
                (self.sort_key)(
                    self.handle,
                    input.as_ptr(),
                    size,
                    output.as_mut_ptr(),
                    capacity,
                )
            };
            if written <= 0 {
                return None;
            }
            output.resize(written as usize, 0);
            if written <= capacity {
                return Some(output);
            }
        }
        None
    }
}

/// 每个目录只创建一次排序器，比较时直接使用预先计算的字节键。
pub(super) fn chinese_keys<'a>(names: impl Iterator<Item = &'a str>) -> Option<Vec<Vec<u8>>> {
    let collator = Collator::open()?;
    names.map(|name| collator.key(name)).collect()
}
