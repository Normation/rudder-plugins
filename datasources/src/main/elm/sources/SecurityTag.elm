module SecurityTag exposing (SecurityTag(..), badgeSecurityTags, decodeSecurityTag, encodeSecurityTag)

{-| Tenants of a datasource, same as in rudder core.
-}

import Html exposing (Html, b, i, span, text)
import Html.Attributes exposing (attribute, class, title)
import Json.Decode exposing (Decoder, andThen, fail, field, list, map, oneOf, string, succeed)
import Json.Encode exposing (Value, object)


type SecurityTag
    = OpenRo
    | OpenRw
    | ByTenants (List String)


decodeSecurityTag : Decoder SecurityTag
decodeSecurityTag =
    oneOf
        [ string
            |> andThen
                (\s ->
                    case s of
                        "open-ro" ->
                            succeed OpenRo

                        "open-rw" ->
                            succeed OpenRw

                        "open" ->
                            succeed OpenRo

                        _ ->
                            fail ("Unknown security tag value: " ++ s)
                )
        , map ByTenants (field "tenants" (list string))
        ]


encodeSecurityTag : SecurityTag -> Value
encodeSecurityTag tag =
    case tag of
        OpenRo ->
            Json.Encode.string "open-ro"

        OpenRw ->
            Json.Encode.string "open-rw"

        ByTenants tenants ->
            object [ ( "tenants", Json.Encode.list Json.Encode.string tenants ) ]


badgeSecurityTags : Maybe SecurityTag -> Html msg
badgeSecurityTags mTag =
    case mTag of
        Just (ByTenants tenants) ->
            let
                label =
                    if List.isEmpty tenants then
                        "no tenants"

                    else
                        String.join ", " tenants
            in
            span
                [ class "tenants-label"
                , attribute "data-bs-toggle" "tooltip"
                , attribute "data-bs-placement" "top"
                , title ("Tenants: " ++ label)
                ]
                [ i [ class "fa fa-building" ] []
                , b [] [ text (String.fromInt (List.length tenants)) ]
                ]

        _ ->
            text ""
