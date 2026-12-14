use std::any::TypeId;
use std::borrow::Cow;
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, VecDeque};

/// 能出现在文档里的类型。结构体用 `#[derive(ApiType)]`。
pub trait ApiType: 'static {
    fn shape() -> Shape;
}

/// 类型的结构。`dataType` 的显示名沿用 Java 的写法(String、Integer、Long、List<X>…)。
pub enum Shape {
    /// 单值类型,值是显示名。
    Scalar(&'static str),
    Struct(StructShape),
    List(TypeInfo),
    Map(TypeInfo, TypeInfo),
    /// 结构不固定,如 `serde_json::Value`。
    Any,
}

impl Shape {
    pub fn data_type(&self) -> String {
        match self {
            Shape::Scalar(s) => (*s).to_string(),
            Shape::Struct(s) => s.name.clone(),
            Shape::List(e) => format!("List<{}>", e.shape().data_type()),
            Shape::Map(k, v) => {
                format!("Map<{}, {}>", k.shape().data_type(), v.shape().data_type())
            }
            Shape::Any => "Object".to_string(),
        }
    }

    pub(crate) fn is_base(&self) -> bool {
        matches!(self, Shape::Scalar(_))
    }

    /// 文档里的模型全名,对应 Java 的类全名。
    pub(crate) fn full_name(&self) -> String {
        match self {
            Shape::Struct(s) => s.full_name.to_string(),
            _ => self.data_type(),
        }
    }

    pub(crate) fn model_type(&self) -> &'static str {
        match self {
            Shape::Scalar(_) => crate::model_type::BASE_DATA,
            Shape::List(_) => crate::model_type::ARRAY,
            _ => crate::model_type::OBJECT,
        }
    }

    /// 需要展开子字段的结构体类型,以及它是否在列表里。
    pub(crate) fn child(self) -> Option<(StructShape, bool)> {
        match self {
            Shape::Struct(s) => Some((s, false)),
            Shape::List(e) => match e.shape() {
                Shape::Struct(s) => Some((s, true)),
                _ => None,
            },
            Shape::Map(_, v) => match v.shape() {
                Shape::Struct(s) => Some((s, false)),
                _ => None,
            },
            _ => None,
        }
    }
}

/// 类型的引用。结构按需生成,递归类型不会无限展开。
#[derive(Clone, Copy)]
pub struct TypeInfo(fn() -> Shape);

impl TypeInfo {
    pub fn of<T: ApiType + ?Sized>() -> Self {
        TypeInfo(T::shape)
    }

    pub fn shape(&self) -> Shape {
        (self.0)()
    }
}

pub struct StructShape {
    pub id: TypeId,
    /// 模块路径 + 类型名,不含泛型参数。
    pub full_name: &'static str,
    /// 显示名,泛型写成 `Page<User>`。
    pub name: String,
    /// `#[api(name = "…")]`。
    pub title: Option<&'static str>,
    pub fields: fn() -> Vec<Field>,
}

/// 一个结构体字段,由派生宏生成。
pub struct Field {
    /// 返回 JSON 里的字段名。
    pub name: &'static str,
    /// 请求里的参数名(serde 的 deserialize 名)。
    pub request_name: &'static str,
    pub ty: TypeInfo,
    pub long_type: &'static str,
    pub value: &'static str,
    pub description: &'static str,
    pub example: &'static str,
    pub default_value: &'static str,
    pub data_type: Option<&'static str>,
    pub required: bool,
    pub hidden: bool,
    pub force: bool,
    pub position: i32,
    pub flatten: bool,
    pub skip_serialize: bool,
    pub skip_deserialize: bool,
}

pub fn generic_name(name: &str, args: &[Shape]) -> String {
    if args.is_empty() {
        return name.to_string();
    }
    let args: Vec<String> = args.iter().map(Shape::data_type).collect();
    format!("{name}<{}>", args.join(", "))
}

macro_rules! scalar {
    ($name:literal: $($t:ty),+) => {$(
        impl ApiType for $t {
            fn shape() -> Shape { Shape::Scalar($name) }
        }
    )+};
}

scalar!("Boolean": bool);
scalar!("Integer": i8, i16, i32, u8, u16);
// u32 归为 Long:超过 i32 上限的值仍是合法的,归为 Integer 会被类型校验误拦
scalar!("Long": i64, u32, u64, isize, usize, i128, u128);
scalar!("Float": f32);
scalar!("Double": f64);
scalar!("String": String, str, &'static str, char, std::path::PathBuf, Cow<'static, str>);
scalar!("Number": serde_json::Number);

impl ApiType for serde_json::Value {
    fn shape() -> Shape {
        Shape::Any
    }
}

impl ApiType for () {
    fn shape() -> Shape {
        Shape::Any
    }
}

macro_rules! transparent {
    ($($w:ident),+) => {$(
        impl<T: ApiType> ApiType for $w<T> {
            fn shape() -> Shape { T::shape() }
        }
    )+};
}
use std::rc::Rc;
use std::sync::Arc;
transparent!(Option, Box, Arc, Rc);

macro_rules! list {
    ($($w:ident),+) => {$(
        impl<T: ApiType> ApiType for $w<T> {
            fn shape() -> Shape { Shape::List(TypeInfo::of::<T>()) }
        }
    )+};
}
list!(Vec, VecDeque, BTreeSet);

impl<T: ApiType, S: 'static> ApiType for HashSet<T, S> {
    fn shape() -> Shape {
        Shape::List(TypeInfo::of::<T>())
    }
}

impl<T: ApiType, const N: usize> ApiType for [T; N] {
    fn shape() -> Shape {
        Shape::List(TypeInfo::of::<T>())
    }
}

impl<K: ApiType, V: ApiType, S: 'static> ApiType for HashMap<K, V, S> {
    fn shape() -> Shape {
        Shape::Map(TypeInfo::of::<K>(), TypeInfo::of::<V>())
    }
}

impl<K: ApiType, V: ApiType> ApiType for BTreeMap<K, V> {
    fn shape() -> Shape {
        Shape::Map(TypeInfo::of::<K>(), TypeInfo::of::<V>())
    }
}
